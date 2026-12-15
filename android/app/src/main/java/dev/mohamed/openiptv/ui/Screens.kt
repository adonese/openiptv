package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.ContentRating

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.itemsIndexed as lazyItemsIndexed
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RemoveDone
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.PlatformImeOptions
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mohamed.openiptv.BuildConfig
import dev.mohamed.openiptv.account.AccountOnboardingLauncher
import dev.mohamed.openiptv.account.AccountSession
import dev.mohamed.openiptv.account.AccountState
import dev.mohamed.openiptv.core.ProviderUrlParser
import dev.mohamed.openiptv.core.isDirectM3uSeries
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.airDate
import dev.mohamed.openiptv.domain.archiveCovers
import dev.mohamed.openiptv.domain.groupedExactMediaCandidates
import dev.mohamed.openiptv.domain.mediaTechnicalInfo
import dev.mohamed.openiptv.domain.parseProviderTitle
import dev.mohamed.openiptv.domain.providerTitleForDisplay
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.selectContinuationItems
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.MediaPresentation
import dev.mohamed.openiptv.domain.MediaPresentationCache
import dev.mohamed.openiptv.domain.NativeTitleParser
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.domain.technicalInfoCompactLabel
import dev.mohamed.openiptv.domain.technicalInfoDetailLabel
import dev.mohamed.openiptv.domain.technicalInfoIdentityKey
import dev.mohamed.openiptv.domain.videoQualityBadgeLabel
import dev.mohamed.openiptv.domain.videoQualityDetailLabel
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.PreviewVideoQuality
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.RecommendationAction
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingStatus
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.skippedByFillerSwitch
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.subtitle.SubtitleConfigurationStatus
import java.text.NumberFormat
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged

internal object SearchTestTags {
    const val LibraryQuery = "library-search-query"
    const val GlobalQuery = "global-search-query"
    const val ClearQuery = "search-clear-query"
    const val Retry = "search-retry"
    const val ResultsList = "search-results-list"
    fun resultSection(type: ContentType) = "search-result-section-${type.name.lowercase()}"
    fun resultRow(type: ContentType) = "search-result-row-${type.name.lowercase()}"
}

internal object MediaGridTestTags {
    const val Grid = "media-grid"
}

internal object TvDiscoveryTestTags {
    const val Chrome = "tv-discovery-chrome"
    const val Grid = "tv-discovery-grid"
    const val SummaryTitle = "tv-discovery-summary-title"
    const val SummaryMetadata = "tv-discovery-summary-metadata"
    const val ProgramProgress = "tv-discovery-program-progress"
    const val ResumeProgress = "tv-discovery-resume-progress"
    const val TypeFilter = "tv-discovery-type-filter"
    fun typeFilterOption(type: ContentType?) = "tv-discovery-type-${type?.name?.lowercase() ?: "all"}"
    fun card(mediaId: String) = "tv-discovery-card-${mediaId.settingsTagSegment().ifBlank { "empty" }}"
}

internal object TvPersonalizedRailTestTags {
    const val Container = "tv-personalized-rail"
    const val Status = "tv-personalized-rail-status"
    fun card(itemId: String) = "tv-personalized-rail-card-${itemId.settingsTagSegment()}"
}

internal object LibraryCategoryRowTestTags {
    const val All = "library-category-all"
    const val StartOverflow = "library-category-start-overflow"
    const val EndOverflow = "library-category-end-overflow"
    const val Row = "library-category-row"
    fun category(remoteId: String) = "library-category-${remoteId.settingsTagSegment().ifBlank { "empty" }}"
    fun category(providerId: Long, remoteId: String) = "library-category-${providerId}-${remoteId.settingsTagSegment().ifBlank { "empty" }}"
}

internal object LibraryCategoryPrefixTestTags {
    const val Selector = "library-category-prefix-selector"
    const val All = "library-category-prefix-all"
    fun option(prefix: LibraryCategoryPrefix) =
        "library-category-prefix-${prefix.providerId}-${prefix.value.settingsTagSegment().ifBlank { "empty" }}"
}

internal object LibraryScreenTestTags {
    const val Retry = "library-retry"
    const val LoadMore = "library-load-more"
    const val LoadMoreError = "library-load-more-error"
    const val ShowHiddenChannels = "library-show-hidden-channels"
    fun hiddenChannelMenu(mediaId: String) =
        "hidden-channel-menu-${mediaId.settingsTagSegment().ifBlank { "empty" }}"
    fun hiddenChannelAction(mediaId: String) =
        "hidden-channel-action-${mediaId.settingsTagSegment().ifBlank { "empty" }}"
    fun hiddenChannelCancel(mediaId: String) =
        "hidden-channel-cancel-${mediaId.settingsTagSegment().ifBlank { "empty" }}"
}

private const val LIBRARY_HEADER_FOCUS_KEY = "library-header-search"

internal object GuideScreenTestTags {
    const val Header = "guide-header"
    const val Earlier = "guide-earlier"
    const val Now = "guide-now"
    const val Later = "guide-later"
    /** TV: the visible day; OK opens the days to jump to. */
    const val DayPicker = "guide-day-picker"
    const val DayMenu = "guide-day-menu"
    fun day(dayStart: Long) = "guide-day-$dayStart"
    const val TimeRuler = "guide-time-ruler"
    const val Retry = "guide-retry"
    fun channelRow(mediaId: String) = "guide-channel-row-$mediaId"
    fun channelAction(mediaId: String) = "guide-channel-action-$mediaId"
    fun programStrip(mediaId: String) = "guide-program-strip-$mediaId"
    fun programCard(programId: String) = "guide-program-card-$programId"
    fun programRetry(mediaId: String) = "guide-program-retry-$mediaId"
    const val FocusDetails = "guide-focus-details"
    const val RecordDialog = "guide-record-dialog"
    const val RecordConfirm = "guide-record-confirm"
    const val RecordCancel = "guide-record-cancel"
}

internal object ContentFocusTestTags {
    const val PassivePane = "content-focus-passive-pane"
}

internal object HomeTestTags {
    const val EmptyAddProvider = "home-empty-add-provider"
    const val EmptyProviderStatus = "home-empty-provider-status"
    const val ContinuationError = "home-continuation-error"
    const val DiscoveryHero = "home-discovery-hero"
    const val DiscoveryTitle = "home-discovery-title"
    const val DiscoveryMetadata = "home-discovery-metadata"
    fun continuationRow(sectionId: String) = "home-continuation-row-$sectionId"
    fun continuationCard(itemId: String) = "home-continuation-card-$itemId"
    fun continuationMore(itemId: String) = "home-continuation-more-$itemId"
    fun continuationMenu(itemId: String) = "home-continuation-menu-$itemId"
    fun continuationDetails(itemId: String) = "home-continuation-details-$itemId"
    fun continuationStartOver(itemId: String) = "home-continuation-start-over-$itemId"
    fun continuationMarkWatched(itemId: String) = "home-continuation-mark-watched-$itemId"
    fun continuationRemove(itemId: String) = "home-continuation-remove-$itemId"
    fun continuationRating(itemId: String) = "home-continuation-rating-$itemId"
}

internal object ProviderCardTestTags {
    const val ActionsRow = "provider-card-actions"
    const val DeleteCancel = "provider-card-delete-cancel"
    const val DeleteConfirm = "provider-card-delete-confirm"
    const val DeleteDialog = "provider-card-delete-dialog"
    const val DeleteAction = "provider-card-delete"
    const val EditAction = "provider-card-edit"
    const val Name = "provider-card-name"
    const val Status = "provider-card-status"
    const val SyncAction = "provider-card-sync"
    const val TypeChip = "provider-card-type"
}

internal object ProvidersScreenTestTags {
    const val AddProvider = "providers-add-provider"
}

internal object RecordingCardTestTags {
    const val CancelAction = "recording-card-cancel"
    const val CancelConfirm = "recording-card-cancel-confirm"
    const val CancelDismiss = "recording-card-cancel-dismiss"
    const val CancelDialog = "recording-card-cancel-dialog"
    const val PlayAction = "recording-card-play"
    const val Status = "recording-card-status"
    const val Title = "recording-card-title"
}

internal object SettingsTestTags {
    const val SectionRail = "settings-section-rail"
    const val SectionContent = "settings-section-content"
    const val TmdbAttribution = "settings-about-tmdb-attribution"
    const val SkipDbAttribution = "settings-about-skipdb-attribution"
    fun section(title: String) = "settings-section:$title"
    const val AccountAction = "settings-account-action"
    const val AccountStatus = "settings-account-status"
    const val AccountRetry = "settings-account-retry"
    const val DarkTheme = "settings-dark-theme"
    const val EpgOffsetSlider = "settings-epg-offset-slider"
    const val SubtitleProviderStatus = "settings-subtitle-provider-status"
    const val SubtitleProviderApiKey = "settings-subtitle-provider-api-key"
    const val SubtitleProviderUsername = "settings-subtitle-provider-username"
    const val SubtitleProviderPassword = "settings-subtitle-provider-password"
    const val SubtitleProviderSave = "settings-subtitle-provider-save"
    const val SubtitleProviderRemove = "settings-subtitle-provider-remove"
    const val SubtitleProviderRemoveDialog = "settings-subtitle-provider-remove-dialog"
    const val SubtitleProviderRemoveConfirm = "settings-subtitle-provider-remove-confirm"
    const val SubtitleProviderRemoveCancel = "settings-subtitle-provider-remove-cancel"
    const val SubtitleProviderError = "settings-subtitle-provider-error"
    const val SubtitleProviderLoading = "settings-subtitle-provider-loading"
    const val ChangePinAction = "settings-change-pin"
    const val RemovePinAction = "settings-remove-pin"
    const val RemovePinCancel = "settings-remove-pin-cancel"
    const val RemovePinConfirm = "settings-remove-pin-confirm"
    const val RemovePinDialog = "settings-remove-pin-dialog"
    fun enumRow(title: String) = "settings-enum-row-${title.settingsTagSegment()}"
    fun enumOption(title: String, value: String) = "settings-enum-option-${title.settingsTagSegment()}-${value.settingsTagSegment()}"
}

internal object DetailsTestTags {
    const val OtherVersionsAction = "details-other-versions-action"
    const val SkipFiller = "details-skip-filler"
    const val EpisodeFillerBadge = "details-episode-filler-badge"
    const val ContentList = "details-content-list"
    const val Hero = "details-hero"
    const val HeroMetadata = "details-hero-metadata"
    const val HeroSynopsis = "details-hero-synopsis"
    const val HeroSubtitleBadge = "details-hero-subtitle-badge"
    const val HeroQualityBadge = "details-hero-quality-badge"
    const val HeroSizeBadge = "details-hero-size-badge"
    const val HeroTitle = "details-hero-title"
    const val ActionsRow = "details-actions-row"
    const val MetadataCard = "details-metadata-card"
    const val EpisodeRow = "details-episode-row"
    const val EpisodeTitle = "details-episode-title"
    const val EpisodeTechnicalInfo = "details-episode-technical-info"
    const val EpisodeProgress = "details-episode-progress"
    const val PlayAction = "details-play-action"
    const val SeriesContinueAction = "details-series-continue-action"
    const val SeasonSelector = "details-season-selector"
    const val StartOverAction = "details-start-over-action"
    const val FavoriteAction = "details-favorite-action"
    const val RecordAction = "details-record-action"
    const val MultiViewAction = "details-multiview-action"
    const val Retry = "details-retry"
    const val SeriesLoading = "details-series-loading"
    const val SeriesError = "details-series-error"
    const val SeriesEmpty = "details-series-empty"
    const val SeriesRetry = "details-series-retry"
    // TV series split view.
    const val SeriesSplitView = "details-series-split-view"
    const val SeriesInfoColumn = "details-series-info-column"
    const val HeroArtwork = "details-hero-artwork"
    const val SeriesNextEpisode = "details-series-next-episode"
    const val SeriesMoreAction = "details-series-more-action"
    const val SeriesMoreMenu = "details-series-more-menu"
    const val EpisodeWatchedBadge = "details-episode-watched-badge"
    const val EpisodeList = "details-episode-list"
    const val EpisodeListTitle = "details-episode-list-title"
    const val RefreshEpisodes = "details-refresh-episodes"
    const val EpisodeDescription = "details-episode-description"
    const val EpisodeLanguageTag = "details-episode-language-tag"
    const val EpisodeStillFallback = "details-episode-still-fallback"
    const val SeriesAboutAction = "details-series-about-action"
    const val SeriesAboutDialog = "details-series-about"
    const val SeriesAboutText = "details-series-about-text"
    const val SeriesAboutClose = "details-series-about-close"
    const val SeriesAboutTmdbCredit = "details-series-about-tmdb-credit"
    // TV movie Details.
    const val MovieDetails = "details-movie"
    const val MovieInfoColumn = "details-movie-info-column"
    const val MovieStarring = "details-movie-starring"
    const val MovieProgress = "details-movie-progress"
    const val MovieMoreAction = "details-movie-more-action"
    const val MovieMoreMenu = "details-movie-more-menu"
    const val MovieTrailerAction = "details-movie-trailer-action"
    const val MovieAboutAction = "details-movie-about-action"
    const val MovieAboutDialog = "details-movie-about"
    const val MovieAboutText = "details-movie-about-text"
    const val MovieAboutClose = "details-movie-about-close"
    // A live channel's catch-up schedule.
    const val ScheduleHeading = "details-schedule-heading"
    const val ScheduleDays = "details-schedule-days"
    const val ScheduleLoading = "details-schedule-loading"
    const val ScheduleEmpty = "details-schedule-empty"
    const val ScheduleHourBlocksNote = "details-schedule-hour-blocks-note"
    const val ScheduleLiveBadge = "details-schedule-live-badge"
    fun scheduleDay(dayStart: Long) = "details-schedule-day-$dayStart"
    fun scheduleProgramme(programId: String) = "details-schedule-programme-$programId"
    fun seasonRange(season: Int, index: Int) = "details-season-range-$season-$index"
    fun seasonOption(season: Int) = "details-season-option-$season"
    fun episodeRow(episodeId: String) = "details-episode-row-${episodeId.settingsTagSegment()}"
    fun episodeActionsMenu(episodeId: String) = "details-episode-actions-${episodeId.settingsTagSegment()}"
    fun episodeActionsCancel(episodeId: String) = "details-episode-actions-cancel-${episodeId.settingsTagSegment()}"
    fun episodeMarkWatched(episodeId: String) = "details-episode-mark-watched-${episodeId.settingsTagSegment()}"
    fun episodeMarkUnwatched(episodeId: String) = "details-episode-mark-unwatched-${episodeId.settingsTagSegment()}"
    fun episodeOptions(episodeId: String) = "details-episode-options-${episodeId.settingsTagSegment()}"
    fun episodeAboutAction(episodeId: String) = "details-episode-about-action-${episodeId.settingsTagSegment()}"
    fun episodeAbout(episodeId: String) = "details-episode-about-${episodeId.settingsTagSegment()}"
    fun episodeAboutText(episodeId: String) = "details-episode-about-text-${episodeId.settingsTagSegment()}"
    fun episodeAboutClose(episodeId: String) = "details-episode-about-close-${episodeId.settingsTagSegment()}"
    fun episodeTechnicalInfo(episodeId: String) =
        "details-episode-technical-info-${episodeId.settingsTagSegment()}"
}

internal object RefreshStatusTestTags {
    const val Error = "refresh-status-error"
    const val Loading = "refresh-status-loading"
    const val Retry = "refresh-status-retry"
}

internal fun mediaShelfPadding(deviceClass: AppDeviceClass): PaddingValues =
    when (deviceClass) {
        AppDeviceClass.Television -> PaddingValues(horizontal = 24.dp, vertical = 22.dp)
        AppDeviceClass.Wide -> PaddingValues(horizontal = 10.dp, vertical = 14.dp)
        AppDeviceClass.Phone -> PaddingValues(horizontal = 4.dp, vertical = 8.dp)
    }

internal fun mediaShelfItemPadding(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 6.dp
        AppDeviceClass.Wide -> 3.dp
        AppDeviceClass.Phone -> 0.dp
    }

internal fun searchControlVerticalPadding(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 2.dp
        AppDeviceClass.Wide -> 4.dp
        AppDeviceClass.Phone -> 0.dp
    }

internal fun libraryCategoryChipLabelMaxWidth(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 300.dp
        AppDeviceClass.Wide -> 260.dp
        AppDeviceClass.Phone -> 220.dp
    }

internal fun mediaShelfCardWidth(entry: MediaEntry, deviceClass: AppDeviceClass): Dp {
    val landscapeWidth = if (deviceClass.isTelevision) 270.dp else 235.dp
    val posterWidth = if (deviceClass.isTelevision) 205.dp else 185.dp
    return if (entry.cardArtworkAspectRatio() > 1f) landscapeWidth else posterWidth
}

internal fun mediaShelfCacheAhead(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 920.dp
        AppDeviceClass.Wide -> 620.dp
        AppDeviceClass.Phone -> 360.dp
    }

internal fun mediaShelfCacheBehind(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 420.dp
        AppDeviceClass.Wide -> 260.dp
        AppDeviceClass.Phone -> 140.dp
    }

@OptIn(ExperimentalFoundationApi::class)
internal fun mediaShelfCacheWindow(deviceClass: AppDeviceClass): LazyLayoutCacheWindow =
    LazyLayoutCacheWindow(
        ahead = mediaShelfCacheAhead(deviceClass),
        behind = mediaShelfCacheBehind(deviceClass),
    )

internal fun mediaGridPadding(deviceClass: AppDeviceClass): PaddingValues =
    when (deviceClass) {
        AppDeviceClass.Television -> PaddingValues(start = TvScreenGutter, top = 10.dp, end = TvScreenGutter, bottom = 72.dp)
        AppDeviceClass.Wide -> PaddingValues(start = 8.dp, top = 14.dp, end = 8.dp, bottom = 52.dp)
        AppDeviceClass.Phone -> PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = 36.dp)
    }

internal fun tvDiscoveryGridPadding(deviceClass: AppDeviceClass): PaddingValues =
    when (deviceClass) {
        AppDeviceClass.Television -> PaddingValues(start = TvScreenGutter, top = 8.dp, end = TvScreenGutter, bottom = 64.dp)
        AppDeviceClass.Wide -> PaddingValues(start = 8.dp, top = 4.dp, end = 8.dp, bottom = 52.dp)
        AppDeviceClass.Phone -> PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = 36.dp)
    }

internal fun mediaGridItemPadding(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 6.dp
        AppDeviceClass.Wide -> 3.dp
        AppDeviceClass.Phone -> 0.dp
    }

internal fun libraryGridMinWidth(type: ContentType, deviceClass: AppDeviceClass): Dp =
    when (type) {
        ContentType.LIVE -> if (deviceClass.isTelevision) 230.dp else 230.dp
        ContentType.MOVIE,
        ContentType.SERIES,
        ContentType.EPISODE -> if (deviceClass.isTelevision) 160.dp else 170.dp
    }

internal fun tvDiscoveryColumnCount(
    deviceClass: AppDeviceClass,
    viewportWidth: Dp = 960.dp,
): Int = when {
    !deviceClass.isTelevision -> 1
    viewportWidth >= 1_180.dp -> 4
    viewportWidth >= 900.dp -> 3
    viewportWidth >= 720.dp -> 2
    else -> 1
}

internal fun tvDiscoveryUsesSplitHeader(viewportWidth: Dp): Boolean = viewportWidth >= 720.dp

internal fun tvDiscoveryCardHeight(fontScale: Float): Dp = when {
    fontScale >= 1.75f -> 164.dp
    fontScale >= 1.3f -> 140.dp
    else -> 116.dp
}

internal fun tvPersonalizedRailHeight(fontScale: Float): Dp =
    tvDiscoveryCardHeight(fontScale) + 94.dp

/**
 * Stable TV discovery presentation state.
 *
 * Compose reports the old card losing focus before the new card gains it. Treating that transient
 * blur as "no selection" made the hero fall back to the first catalog item for one frame. A blur
 * therefore retains the last presented card, while clearing preview only when the blurred card is
 * still the active preview. A subsequent focus event replaces both values without flashing item 1.
 */
internal data class TvDiscoveryFocusState(
    val presentedEntryId: String? = null,
    val previewEntryId: String? = null,
) {
    fun focused(entryId: String): TvDiscoveryFocusState =
        copy(presentedEntryId = entryId, previewEntryId = entryId)

    fun blurred(entryId: String): TvDiscoveryFocusState =
        if (previewEntryId == entryId) copy(previewEntryId = null) else this

    fun reconcile(entryIds: List<String>): TvDiscoveryFocusState {
        val first = entryIds.firstOrNull()
        if (first == null) return TvDiscoveryFocusState()
        return copy(
            presentedEntryId = presentedEntryId?.takeIf(entryIds::contains) ?: first,
            previewEntryId = previewEntryId?.takeIf(entryIds::contains),
        )
    }

    companion object {
        val Saver = listSaver<TvDiscoveryFocusState, String>(
            save = { state -> listOf(state.presentedEntryId.orEmpty(), state.previewEntryId.orEmpty()) },
            restore = { values ->
                TvDiscoveryFocusState(
                    presentedEntryId = values.getOrNull(0)?.takeIf(String::isNotBlank),
                    previewEntryId = values.getOrNull(1)?.takeIf(String::isNotBlank),
                )
            },
        )
    }
}

internal fun shouldShowLibraryCategoryRow(
    deviceClass: AppDeviceClass,
    categories: List<Category>,
): Boolean = !deviceClass.isTelevision || categories.isNotEmpty()

internal fun MediaEntry.discoveryResumeFraction(): Float? {
    if (!hasMeaningfulResumePosition()) return null
    val duration = durationMs?.takeIf { it > 0L } ?: return null
    return (resumePositionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
}

/**
 * "Resume · 35 min left", worded as Details says it; plain "Resume" without a known duration. A
 * title watched for under [RESUME_LABEL_MIN_WATCHED_MS] gets no progress text at all.
 */
internal fun MediaEntry.discoveryResumeLabel(): String? {
    if (!hasMeaningfulResumePosition() || resumePositionMs < RESUME_LABEL_MIN_WATCHED_MS) return null
    val duration = durationMs?.takeIf { it > 0L } ?: return "Resume"
    return "Resume · ${timeLeftLabel(duration - resumePositionMs)}"
}

/** A couple of minutes in reads like a title not yet started: no "Resume · … left" yet. */
internal const val RESUME_LABEL_MIN_WATCHED_MS = 120_000L

internal fun mediaGridCacheAhead(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 1080.dp
        AppDeviceClass.Wide -> 720.dp
        AppDeviceClass.Phone -> 420.dp
    }

internal fun mediaGridCacheBehind(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 540.dp
        AppDeviceClass.Wide -> 300.dp
        AppDeviceClass.Phone -> 180.dp
    }

@OptIn(ExperimentalFoundationApi::class)
internal fun mediaGridCacheWindow(deviceClass: AppDeviceClass): LazyLayoutCacheWindow =
    LazyLayoutCacheWindow(
        ahead = mediaGridCacheAhead(deviceClass),
        behind = mediaGridCacheBehind(deviceClass),
    )

internal fun guideListPadding(deviceClass: AppDeviceClass): PaddingValues =
    when (deviceClass) {
        // TV cells never scale on focus: the rows start right under the time bar.
        AppDeviceClass.Television -> PaddingValues(top = 6.dp, bottom = 32.dp)
        AppDeviceClass.Wide -> PaddingValues(top = 8.dp, bottom = 48.dp)
        AppDeviceClass.Phone -> PaddingValues(bottom = 36.dp)
    }

internal fun guideRowHorizontalPadding(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> TvScreenGutter
        AppDeviceClass.Wide -> 6.dp
        AppDeviceClass.Phone -> 0.dp
    }

internal fun guideProgramStripPadding(deviceClass: AppDeviceClass): PaddingValues =
    when (deviceClass) {
        AppDeviceClass.Television -> PaddingValues(start = 12.dp, top = 8.dp, end = 18.dp, bottom = 8.dp)
        AppDeviceClass.Wide -> PaddingValues(start = 6.dp, top = 6.dp, end = 10.dp, bottom = 6.dp)
        AppDeviceClass.Phone -> PaddingValues(end = 4.dp, bottom = 2.dp)
    }

internal fun guideChannelCacheAhead(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 520.dp
        AppDeviceClass.Wide -> 420.dp
        AppDeviceClass.Phone -> 300.dp
    }

internal fun guideChannelCacheBehind(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 208.dp
        AppDeviceClass.Wide -> 160.dp
        AppDeviceClass.Phone -> 94.dp
    }

@OptIn(ExperimentalFoundationApi::class)
internal fun guideChannelCacheWindow(deviceClass: AppDeviceClass): LazyLayoutCacheWindow =
    LazyLayoutCacheWindow(
        ahead = guideChannelCacheAhead(deviceClass),
        behind = guideChannelCacheBehind(deviceClass),
    )

internal fun guideProgramCacheAhead(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 620.dp
        AppDeviceClass.Wide -> 520.dp
        AppDeviceClass.Phone -> 360.dp
    }

internal fun guideProgramCacheBehind(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> 300.dp
        AppDeviceClass.Wide -> 230.dp
        AppDeviceClass.Phone -> 160.dp
    }

@OptIn(ExperimentalFoundationApi::class)
internal fun guideProgramCacheWindow(deviceClass: AppDeviceClass): LazyLayoutCacheWindow =
    LazyLayoutCacheWindow(
        ahead = guideProgramCacheAhead(deviceClass),
        behind = guideProgramCacheBehind(deviceClass),
    )

internal fun detailsFocusRowHorizontalPadding(deviceClass: AppDeviceClass): Dp =
    when (deviceClass) {
        AppDeviceClass.Television -> TvScreenGutter
        AppDeviceClass.Wide -> 4.dp
        AppDeviceClass.Phone -> 0.dp
    }

internal fun utilityScreenHorizontalPadding(deviceClass: AppDeviceClass): Dp =
    if (deviceClass.isTelevision) 24.dp else 0.dp

@Composable
fun HomeScreen(state: AppUiState, viewModel: AppViewModel) {
    if (state.providers.isEmpty()) {
        EmptyState(
            title = "Connect your IPTV subscription",
            body = "Open IPTV does not provide channels. Add your existing Xtream, M3U, Stalker/MAG, or Jellyfin account.",
            modifier = Modifier.fillMaxSize(),
            action = {
                Button(
                    onClick = { viewModel.openProviderEditor() },
                    modifier = Modifier.contentFocusTarget().testTag(HomeTestTags.EmptyAddProvider),
                ) {
                    Icon(Icons.Rounded.Add, null)
                    Text("Add provider", Modifier.padding(start = 8.dp))
                }
            },
        )
        return
    }
    val continuationSections = state.continuationFeed.sections
    val hasHomeContent = state.homeRows.isNotEmpty() || continuationSections.isNotEmpty() ||
        state.footballFixtures.items.isNotEmpty()
    val deviceClass = LocalAppDeviceClass.current
    if (deviceClass.isTelevision) {
        TvHomeBrowse(state = state, viewModel = viewModel, modifier = Modifier.fillMaxSize())
        return
    }
    if (state.busy && !hasHomeContent) {
        ContentFocusLoadingPane("Building your home screen")
        return
    }
    if (state.rowScreenError != null && !hasHomeContent) {
        ContentFocusEmptyState("Home failed", state.rowScreenError, Modifier.fillMaxSize()) { focusModifier ->
            FilledTonalButton(onClick = viewModel::retryRowScreen, modifier = focusModifier) {
                Text("Retry")
            }
        }
        return
    }
    if (
        !hasHomeContent &&
        !state.continuationFeed.loading && state.continuationFeed.error == null &&
        !state.footballFixtures.loading && state.footballFixtures.error == null
    ) {
        EmptyState(
            "No content yet",
            "Your provider is connected but its catalog is still empty. Start a synchronization or check the provider status.",
            Modifier.fillMaxSize(),
        ) {
            FilledTonalButton(
                onClick = { viewModel.navigateRoot(AppRoute.Providers) },
                modifier = Modifier.contentFocusTarget().testTag(HomeTestTags.EmptyProviderStatus),
            ) {
                Icon(Icons.Rounded.Sync, null)
                Text("Provider status", Modifier.padding(start = 8.dp))
            }
        }
        return
    }
    ReconcileBrowseFocusShelvesEffect(
        shelves = buildList {
            if (state.footballFixtures.items.isNotEmpty()) {
                add(
                    BrowseFocusShelf(
                        key = "football-fixtures",
                        itemKeys = state.footballFixtures.items.map { fixture ->
                            "fixture:${fixture.providerId}:${fixture.id.length}:${fixture.id}"
                        },
                    ),
                )
            }
            continuationSections.forEach { section ->
                add(
                    BrowseFocusShelf(
                        key = "continuation:${section.id}",
                        itemKeys = section.items.map { item -> "continuation:${item.tvPersonalizedFocusKey()}" },
                    ),
                )
            }
            state.homeRows.forEach { row ->
                add(
                    BrowseFocusShelf(
                        key = "media:${row.title}",
                        itemKeys = row.items.map { entry -> "${row.title}:${entry.id}" },
                    ),
                )
            }
        },
        // A local-only publication intentionally omits discovery while the cached/remote snapshot
        // is still loading. Do not mistake that transient shape for a permanently removed card.
        resolveMissingTarget = !state.continuationFeed.loading && !state.footballFixtures.loading,
    )
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(contentType = "home-title") {
                SectionTitle(
                    "Watch",
                    state.providers.firstOrNull { it.id == state.selectedProviderId }?.name ?: "All connected providers",
                )
            }
            if (state.busy || state.rowScreenError != null) {
                item(key = "home-refresh-status", contentType = "refresh-status") {
                    InlineRefreshStatus(state.busy, state.rowScreenError, viewModel::retryRowScreen)
                }
            }
            if (state.continuationFeed.error != null) {
                item(key = "home-continuation-error", contentType = "refresh-status") {
                    InlineRefreshStatus(
                        loading = false,
                        error = state.continuationFeed.error,
                        onRetry = viewModel::retryContinuationFeed,
                        modifier = Modifier.testTag(HomeTestTags.ContinuationError),
                    )
                }
            } else if (state.continuationFeed.loading && continuationSections.isNotEmpty()) {
                item(key = "home-continuation-loading", contentType = "refresh-status") {
                    InlineRefreshStatus(loading = true, error = null, onRetry = {})
                }
            }
            if (state.footballFixtures.error != null) {
                item(key = "home-football-error", contentType = "refresh-status") {
                    InlineRefreshStatus(
                        loading = false,
                        error = state.footballFixtures.error,
                        onRetry = viewModel::retryRowScreen,
                    )
                }
            } else if (state.footballFixtures.loading && state.footballFixtures.items.isNotEmpty()) {
                item(key = "home-football-loading", contentType = "refresh-status") {
                    InlineRefreshStatus(loading = true, error = null, onRetry = {})
                }
            }
            if (state.footballFixtures.items.isNotEmpty()) {
                item(key = "football-fixtures", contentType = "football-fixtures") {
                    FootballFixturesRow(
                        fixtures = state.footballFixtures.items,
                        onFixtureClick = viewModel::openMatchCenter,
                        onViewAll = { viewModel.navigateRoot(AppRoute.Sports) },
                    )
                }
            }
            continuationSections.forEachIndexed { index, section ->
                item(key = "continuation:${section.id}", contentType = "continuation-row") {
                    ContinuationRow(
                        section = section,
                        viewModel = viewModel,
                        focusFirstItem = index == 0,
                    )
                }
            }
            lazyItemsIndexed(state.homeRows, key = { _, row -> row.title }, contentType = { _, _ -> "home-row" }) { index, row ->
                MediaRow(
                    row,
                    state.homePrograms,
                    viewModel,
                    focusFirstItem = continuationSections.isEmpty() && index == 0,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaRow(
    row: HomeRow,
    programs: Map<String, List<Program>>,
    viewModel: AppViewModel,
    focusFirstItem: Boolean = false,
    onFocusedEntryChange: (MediaEntry, Boolean) -> Unit = { _, _ -> },
) {
    val deviceClass = LocalAppDeviceClass.current
    val rowState = rememberLazyListState(cacheWindow = mediaShelfCacheWindow(deviceClass))
    RestoreBrowseShelfFocusEffect(rowState, row.items.map { entry -> "${row.title}:${entry.id}" })
    Column(Modifier.focusGroup()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = utilityScreenHorizontalPadding(deviceClass)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                row.title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.mediaSectionTitle,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.weight(1f))
            row.type?.let { type ->
                TextButton(onClick = { viewModel.navigateRoot(AppRoute.Library(type)) }) { Text("View all") }
            }
        }
        LazyRow(
            state = rowState,
            modifier = Modifier.focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = mediaShelfPadding(deviceClass),
        ) {
            lazyItemsIndexed(row.items, key = { _, entry -> entry.id }, contentType = { _, entry -> entry.type }) { index, entry ->
                MediaCard(
                    entry = entry,
                    program = programs[entry.id]?.firstOrNull(),
                    journeyFocusKey = "${row.title}:${entry.id}",
                    onClick = {
                        if (rowOpensPlayer(row, entry)) {
                            viewModel.requestPlay(entry)
                        } else {
                            viewModel.openDetails(entry.id)
                        }
                    },
                    onFocusChanged = { focused -> onFocusedEntryChange(entry, focused) },
                    modifier = Modifier
                        .contentFocusTarget(focusFirstItem && index == 0)
                        .padding(mediaShelfItemPadding(deviceClass))
                        .width(mediaShelfCardWidth(entry, deviceClass)),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContinuationRow(
    section: FeedSection,
    viewModel: AppViewModel,
    focusFirstItem: Boolean,
    onFocusedEntryChange: (MediaEntry, Boolean) -> Unit = { _, _ -> },
) {
    val deviceClass = LocalAppDeviceClass.current
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    fun preserveFocusForMutation() {
        if (deviceClass.isTelevision && journeyRouteKey != null) {
            journeyState?.requestFocusRestore(journeyRouteKey)
        }
    }
    val rowState = rememberLazyListState(cacheWindow = mediaShelfCacheWindow(deviceClass))
    RestoreBrowseShelfFocusEffect(rowState, section.items.map { item -> "continuation:${item.tvPersonalizedFocusKey()}" })
    LaunchedEffect(rowState, section.items) {
        snapshotFlow { rowState.layoutInfo.visibleItemsInfo.map { it.index }.toSet() }
            .distinctUntilChanged()
            .collect { visibleIndexes ->
                visibleIndexes.forEach { index ->
                    section.items.getOrNull(index)?.let(viewModel::recordRecommendationExposure)
                }
            }
    }
    Column(Modifier.focusGroup().testTag(HomeTestTags.continuationRow(section.id))) {
        Text(
            section.title.ifBlank { "Continue watching" },
            modifier = Modifier
                .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                .semantics { heading() },
            style = MaterialTheme.typography.mediaSectionTitle,
            fontWeight = FontWeight.SemiBold,
        )
        LazyRow(
            state = rowState,
            modifier = Modifier.focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = mediaShelfPadding(deviceClass),
        ) {
            lazyItemsIndexed(
                section.items,
                key = { _, item -> item.tvPersonalizedFocusKey() },
                contentType = { _, _ -> "continuation-card" },
            ) { index, item ->
                ContinuationCard(
                    item = item,
                    onPlay = {
                        when (item.primaryAction()) {
                            ContinuationPrimaryAction.DETAILS -> viewModel.requestOpenFeedItemDetails(item)
                            ContinuationPrimaryAction.PLAY -> viewModel.requestPlayFeedItem(item)
                        }
                    },
                    onViewDetails = { viewModel.requestOpenFeedItemDetails(item) },
                    onStartOver = { viewModel.requestStartOverFeedItem(item) },
                    onMarkWatched = {
                        preserveFocusForMutation()
                        viewModel.markFeedItemWatched(item)
                    },
                    onRemove = {
                        preserveFocusForMutation()
                        viewModel.removeFeedItem(item)
                    },
                    ratings = viewModel.feedItemRatings,
                    onBeforeHide = ::preserveFocusForMutation,
                    focusFirst = focusFirstItem && index == 0,
                    onFocusChanged = { focused ->
                        onFocusedEntryChange(item.continuationDiscoveryEntry(), focused)
                    },
                    modifier = Modifier
                        .padding(mediaShelfItemPadding(deviceClass))
                        .width(mediaShelfCardWidth(item.media, deviceClass)),
                )
            }
        }
    }
}

internal data class TvPersonalizedRailEntry(
    val sectionId: String,
    val sectionTitle: String,
    val item: FeedItem,
) {
    val focusKey: String get() = item.tvPersonalizedFocusKey()
}

internal data class TvPersonalizedShelf(
    val sectionId: String,
    val title: String,
    val entries: List<TvPersonalizedRailEntry>,
)

internal fun tvPersonalizedSemanticShelves(
    sections: List<FeedSection>,
    minimumItems: Int = 2,
    identityKeys: (FeedItem) -> List<String> = FeedItem::feedIdentityKeys,
): List<TvPersonalizedShelf> = sections.mapNotNull { section ->
    if (!section.isSemanticDiscoverySection()) return@mapNotNull null
    val entries = tvPersonalizedRailEntries(listOf(section), limit = section.items.size, identityKeys = identityKeys)
    TvPersonalizedShelf(
        sectionId = section.id,
        title = section.title.ifBlank {
            section.id.substringAfter(':').replace('-', ' ').replaceFirstChar(Char::titlecase)
        },
        entries = entries,
    ).takeIf { entries.size >= minimumItems }
}

// Classification only: preserve the raw item source for exposure/action attribution.
private fun String.tvRecommendationSourceKey(): String = when (trim().uppercase(java.util.Locale.US)) {
    "CONTINUATION", "CONTINUE_WATCHING" -> CONTINUE_WATCHING_SECTION_ID
    "RECOMMENDATIONS", "RECOMMENDED_FOR_YOU" -> "recommended_for_you"
    else -> trim().lowercase(java.util.Locale.US)
}

// The server prepends a compatibility aggregate whose order is not personal rank order.
// Explicit rows own membership, ordering and item metadata; only unmatched aggregate items
// need fallback projection. Never rewrite the action/exposure item while recovering its source.
private fun tvPrimaryRankedSections(
    sections: List<FeedSection>,
    identityKeys: (FeedItem) -> List<String>,
): List<FeedSection> {
    val ranked = sections.filter { it.semantic == null }.map { section ->
        val source = section.id.tvRecommendationSourceKey()
        if (source == section.id) section else section.copy(id = source)
    }
    if (ranked.none { it.id == "personalized" }) return ranked
    val authoritative = ranked.filterNot { it.id == "personalized" }
    val authoritativeIdentities = authoritative.flatMap { section ->
        section.items.flatMap(identityKeys)
    }.toSet()
    val fallback = ranked.filter { it.id == "personalized" }.flatMap { wrapper ->
        wrapper.items.filterNot { item -> identityKeys(item).any(authoritativeIdentities::contains) }
            .groupBy { item ->
                item.sectionId.tvRecommendationSourceKey().takeIf { it.isNotBlank() && it != "personalized" }
                    ?: when {
                        item.continuationType == FeedContinuationType.CONTINUE ||
                            item.continuationType == FeedContinuationType.NEXT -> CONTINUE_WATCHING_SECTION_ID
                        item.reasonCode == dev.mohamed.openiptv.domain.RecommendationReasonCode.NEW_FOR_YOU -> "new_for_you"
                        item.reasonCode == dev.mohamed.openiptv.domain.RecommendationReasonCode.EXPLORE -> "explore"
                        item.reasonCode == dev.mohamed.openiptv.domain.RecommendationReasonCode.DIVERSE_POPULAR -> "diverse_popular"
                        item.reasonCode == dev.mohamed.openiptv.domain.RecommendationReasonCode.HIDDEN_GEM -> "hidden_gem"
                        item.reasonCode == dev.mohamed.openiptv.domain.RecommendationReasonCode.EDITORIAL -> "editorial"
                        // Old personal feeds may carry neither source nor reason. Their aggregate
                        // membership is the only evidence available; retain that compatibility.
                        else -> "personalized"
                    }
            }.map { (source, items) ->
                wrapper.copy(id = source, items = items)
            }
    }
    if (fallback.isEmpty()) return authoritative
    // Add missing pages to their source, not a competing round-robin lane ahead of ranked items.
    val authoritativeSourceIds = authoritative.map { it.id }.toSet()
    val merged = authoritative.mapIndexed { index, section ->
        if (authoritative.indexOfLast { it.id == section.id } != index) section
        else section.copy(items = section.items + fallback.filter { it.id == section.id }.flatMap { it.items })
    }
    return merged + fallback.filterNot { it.id in authoritativeSourceIds }
}

internal fun tvPrimaryPersonalizedShelves(
    sections: List<FeedSection>,
    // The lazy carousel must expose all loaded pages; a fixed preview cap makes Load More
    // advance the cursor without ever making the appended cards reachable by the remote.
    limit: Int = sections.sumOf { it.items.size },
    identityKeys: (FeedItem) -> List<String> = FeedItem::feedIdentityKeys,
): List<TvPersonalizedShelf> {
    // Cached feeds can still contain taxonomy copies. Enforce the TV policy here so every
    // caller (including Home) gets only ranked sections, even for an unknown semantic dimension.
    val rankedSections = tvPrimaryRankedSections(sections, identityKeys)
    val continuationEntries = tvPersonalizedRailEntries(
        sections = rankedSections.filter { section -> section.id == CONTINUE_WATCHING_SECTION_ID },
        limit = limit,
        identityKeys = identityKeys,
    )
    val continuationIdentities = continuationEntries
        .flatMap { entry -> identityKeys(entry.item) }
        .toSet()
    val coreSectionIds = setOf(
        "because_you_watched",
        "your_genres",
        // Retain compatibility with locally generated and older server feeds.
        "personalized",
        "recommended_for_you",
    )
    val recommendationSections = rankedSections.filterNot { section -> section.id == CONTINUE_WATCHING_SECTION_ID }
    val coreEntries = tvPersonalizedRailEntries(
        sections = recommendationSections.filter { section -> section.id in coreSectionIds },
        limit = limit,
        excludedIdentityKeys = continuationIdentities,
        identityKeys = identityKeys,
    )
    val displayedIdentities = continuationIdentities + coreEntries.flatMap { entry -> identityKeys(entry.item) }
    val discoveryEntries = tvPersonalizedRailEntries(
        sections = recommendationSections.filterNot { section -> section.id in coreSectionIds },
        limit = limit,
        excludedIdentityKeys = displayedIdentities,
        identityKeys = identityKeys,
    )
    return buildList {
        if (continuationEntries.isNotEmpty()) {
            add(
                TvPersonalizedShelf(
                    sectionId = CONTINUE_WATCHING_SECTION_ID,
                    title = "Continue watching",
                    entries = continuationEntries,
                ),
            )
        }
        if (coreEntries.isNotEmpty()) {
            add(
                TvPersonalizedShelf(
                    sectionId = "picks_for_you",
                    title = "Picks for you",
                    entries = coreEntries,
                ),
            )
        }
        if (discoveryEntries.isNotEmpty()) {
            add(
                TvPersonalizedShelf(
                    sectionId = "discover",
                    title = "More to explore",
                    entries = discoveryEntries,
                ),
            )
        }
    }
}

internal fun tvPersonalizedRailEntries(
    sections: List<FeedSection>,
    limit: Int = 24,
    excludedIdentityKeys: Set<String> = emptySet(),
    identityKeys: (FeedItem) -> List<String> = FeedItem::feedIdentityKeys,
): List<TvPersonalizedRailEntry> {
    if (limit <= 0 || sections.isEmpty()) return emptyList()
    val continuationSections = sections.filter { it.id == CONTINUE_WATCHING_SECTION_ID }
    val selectedContinuation = selectContinuationItems(
        continuationSections.flatMap(FeedSection::items),
        limit,
    )
    val continuationTitle = continuationSections.firstOrNull()?.title?.ifBlank { "Continue watching" }
        ?: "Continue watching"
    val recommendationSections = sections.filterNot { it.id == CONTINUE_WATCHING_SECTION_ID }
    val seenContent = (excludedIdentityKeys + selectedContinuation.flatMap(identityKeys)).toMutableSet()
    val nextIndexes = IntArray(recommendationSections.size)
    return buildList {
        selectedContinuation.forEach { item ->
            add(TvPersonalizedRailEntry(CONTINUE_WATCHING_SECTION_ID, continuationTitle, item))
        }
        while (size < limit) {
            var advanced = false
            recommendationSections.forEachIndexed { sectionIndex, section ->
                var addedFromSection = false
                while (!addedFromSection && nextIndexes[sectionIndex] < section.items.size) {
                    val item = section.items[nextIndexes[sectionIndex]++]
                    advanced = true
                    val identities = identityKeys(item)
                    if (identities.any(seenContent::contains)) continue
                    seenContent += identities
                    add(
                        TvPersonalizedRailEntry(
                            sectionId = section.id,
                            sectionTitle = section.title.ifBlank { "For you" },
                            item = item,
                        ),
                    )
                    addedFromSection = true
                    if (size >= limit) return@buildList
                }
            }
            if (!advanced) break
        }
    }
}

@Composable
internal fun ContinuationCard(
    item: FeedItem,
    onPlay: () -> Unit,
    onViewDetails: () -> Unit,
    onStartOver: () -> Unit,
    onMarkWatched: () -> Unit,
    onRemove: () -> Unit,
    ratings: FeedItemRatingController? = null,
    onBeforeHide: () -> Unit = {},
    focusFirst: Boolean = false,
    onFocusChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember(item.id) { mutableStateOf(false) }
    RouteModalActiveEffect(menuExpanded)
    val deviceClass = LocalAppDeviceClass.current
    val displayEntry = item.continuationDisplayEntry()
    val title = item.continuationTitle()
    val context = item.continuationContext()
    val progress = item.continuationProgressLabel()
    val reason = item.personalizedReasonLabel()
    val actionLabel = item.continuationActionLabel()
    val semanticLabel = buildList {
        add("$actionLabel $title")
        context.takeIf(String::isNotBlank)?.let(::add)
        progress.takeIf(String::isNotBlank)?.let(::add)
        reason.takeIf { it.isNotBlank() && !progress.contains(it) }?.let(::add)
        add(
            if (deviceClass.isTelevision) {
                "Press and hold Select for item actions"
            } else {
                "Long press or choose More options for item actions"
            },
        )
    }.joinToString(". ")
    val customActions = continuationAccessibilityActions(
        item = item,
        onViewDetails = onViewDetails,
        onStartOver = onStartOver,
        onMarkWatched = onMarkWatched,
        onRemove = onRemove,
        onRate = ratings?.let { controller ->
            { rating: ContentRating ->
                if (rating == ContentRating.NOT_MY_THING && item.isRecommendation()) onBeforeHide()
                controller.rate(item, rating)
            }
        },
    )

    Box(modifier) {
        MediaCard(
            entry = displayEntry,
            onClick = onPlay,
            onLongClick = { menuExpanded = true },
            journeyFocusKey = "continuation:${item.tvPersonalizedFocusKey()}",
            displayTitle = title,
            displaySubtitle = context,
            supportingText = progress,
            badgeLabel = actionLabel,
            detailsEndPadding = if (deviceClass.isTelevision) 12.dp else 52.dp,
            onFocusChanged = onFocusChanged,
            modifier = Modifier
                .fillMaxWidth()
                .contentFocusTarget(focusFirst)
                .semantics(mergeDescendants = true) {
                    contentDescription = semanticLabel
                    this.customActions = customActions
                }
                .testTag(HomeTestTags.continuationCard(item.id)),
        )
        if (!deviceClass.isTelevision) {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(3.dp)
                    .testTag(HomeTestTags.continuationMore(item.id)),
            ) {
                Icon(Icons.Rounded.MoreVert, "More options for $title")
            }
        }
        ContinuationActionsMenu(
            item = item,
            expanded = menuExpanded,
            onDismiss = { menuExpanded = false },
            onViewDetails = onViewDetails,
            onStartOver = onStartOver,
            onMarkWatched = onMarkWatched,
            onRemove = onRemove,
            modifier = Modifier.testTag(HomeTestTags.continuationMenu(item.id)),
            ratings = ratings,
            onBeforeHide = onBeforeHide,
        )
    }
}

internal fun continuationAccessibilityActions(
    item: FeedItem,
    onViewDetails: () -> Unit,
    onStartOver: () -> Unit,
    onMarkWatched: () -> Unit,
    onRemove: () -> Unit,
    onRate: ((ContentRating) -> Unit)? = null,
): List<CustomAccessibilityAction> = buildList {
    add(
        CustomAccessibilityAction(if (item.episode == null) "View details" else "View series") {
            onViewDetails()
            true
        },
    )
    if (item.canStartOver()) add(CustomAccessibilityAction("Start over") { onStartOver(); true })
    if (item.canMarkWatched()) {
        add(
            CustomAccessibilityAction(
                if (item.isRecommendation()) "Mark as already watched" else "Mark watched",
            ) { onMarkWatched(); true },
        )
    }
    // The menu's thumbs, as the same three ratings.
    if (onRate != null && item.ratingTarget() != null) {
        ThumbsOrder.forEach { rating -> add(CustomAccessibilityAction(rating.label) { onRate(rating); true }) }
    }
    if (!item.isRecommendation()) {
        add(CustomAccessibilityAction("Remove from Continue Watching") { onRemove(); true })
    }
}

/**
 * A card's long-press menu: what to do with it, then the title's rating as the same thumbs as
 * Details and the player. Not for me on a recommendation also takes the card off the rows.
 */
@Composable
internal fun ContinuationActionsMenu(
    item: FeedItem,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onViewDetails: () -> Unit,
    onStartOver: () -> Unit,
    onMarkWatched: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    ratings: FeedItemRatingController? = null,
    /** Called before Not for me takes a recommendation off the rows, so focus can be kept. */
    onBeforeHide: () -> Unit = {},
) {
    val watchedActionLabel = if (item.isRecommendation()) "Mark as already watched" else "Mark watched"
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier.consumeTvModalEscapingKeys(onBack = onDismiss),
    ) {
        AppMenuItem(
            text = { Text(if (item.episode == null) "View details" else "View series") },
            leadingIcon = { Icon(Icons.Rounded.VideoLibrary, null) },
            onClick = { onDismiss(); onViewDetails() },
            modifier = Modifier.testTag(HomeTestTags.continuationDetails(item.id)),
        )
        if (item.canStartOver()) {
            AppMenuItem(
                text = { Text("Start over") },
                leadingIcon = { Icon(Icons.Rounded.Replay, null) },
                onClick = { onDismiss(); onStartOver() },
                modifier = Modifier.testTag(HomeTestTags.continuationStartOver(item.id)),
            )
        }
        if (item.canMarkWatched()) {
            AppMenuItem(
                text = { Text(watchedActionLabel) },
                leadingIcon = { Icon(Icons.Rounded.CheckCircle, null) },
                onClick = { onDismiss(); onMarkWatched() },
                modifier = Modifier.testTag(HomeTestTags.continuationMarkWatched(item.id)),
            )
        }
        if (!item.isRecommendation()) {
            AppMenuItem(
                text = { Text("Remove from Continue Watching") },
                leadingIcon = { Icon(Icons.Rounded.Delete, null) },
                onClick = { onDismiss(); onRemove() },
                modifier = Modifier.testTag(HomeTestTags.continuationRemove(item.id)),
            )
        }
        if (ratings != null && item.ratingTarget() != null) {
            val all by ratings.state.collectAsState()
            LaunchedEffect(item.id) { ratings.load(item) }
            val current = all.takeIf { it.itemId == item.id }
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f))
            ThumbsRatingMenuRow(
                idleTitle = item.ratingTitle(),
                rating = current?.rating,
                saving = current?.saving == true,
                failed = current?.error == true,
                enabled = current != null && !current.loading,
                onRating = { rating ->
                    if (rating == ContentRating.NOT_MY_THING && item.isRecommendation()) onBeforeHide()
                    ratings.rate(item, rating)
                },
                onSettled = onDismiss,
                modifier = Modifier.testTag(HomeTestTags.continuationRating(item.id)),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvPersonalizedDiscoveryRail(
    entries: List<TvPersonalizedRailEntry>,
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    viewModel: AppViewModel,
    firstItemFocusRequester: FocusRequester,
    headerFocusRequester: FocusRequester,
    linkFirstItemToChrome: Boolean,
    onFocusedEntryChange: (MediaEntry, Boolean) -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    fun preserveFocusForMutation() {
        if (deviceClass.isTelevision && journeyRouteKey != null) {
            journeyState?.requestFocusRestore(journeyRouteKey)
        }
    }
    val rowState = rememberLazyListState(cacheWindow = mediaShelfCacheWindow(deviceClass))
    RestoreBrowseShelfFocusEffect(rowState, entries.map(TvPersonalizedRailEntry::focusKey))
    LaunchedEffect(rowState, entries) {
        snapshotFlow { rowState.layoutInfo.visibleItemsInfo.map { it.index }.toSet() }
            .distinctUntilChanged()
            .collect { visibleIndexes ->
                visibleIndexes.forEach { index ->
                    entries.getOrNull(index)?.item?.let(viewModel::recordRecommendationExposure)
                }
            }
    }

    val railHeight = tvPersonalizedRailHeight(LocalDensity.current.fontScale)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(railHeight)
            .testTag(TvPersonalizedRailTestTags.Container),
        color = MaterialTheme.colorScheme.surface.copy(alpha = .70f),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(48.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "For you",
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                when {
                    loading -> {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text(
                            "Updating from your watch and search activity",
                            modifier = Modifier.testTag(TvPersonalizedRailTestTags.Status),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    error != null -> {
                        Text(
                            "Recommendations could not refresh",
                            modifier = Modifier.weight(1f).testTag(TvPersonalizedRailTestTags.Status),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(onClick = onRetry) { Text("Retry") }
                    }
                    entries.isNotEmpty() -> Text(
                        "Continue watching, personal picks, and hidden gems",
                        modifier = Modifier.testTag(TvPersonalizedRailTestTags.Status),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    else -> Text(
                        "Watch or choose search results to shape this row",
                        modifier = Modifier.testTag(TvPersonalizedRailTestTags.Status),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (entries.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        when {
                            loading -> "Your catalog stays in place while recommendations load."
                            error != null -> "Catalog browsing remains available below."
                            else -> "Hidden gems will appear here as the profile learns your taste."
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                LazyRow(
                    state = rowState,
                    modifier = Modifier.fillMaxWidth().weight(1f).focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 3.dp, vertical = 3.dp),
                ) {
                    lazyItemsIndexed(
                        entries,
                        key = { _, entry -> entry.focusKey },
                        contentType = { _, _ -> "tv-personalized-card" },
                    ) { index, entry ->
                        TvPersonalizedDiscoveryCard(
                            entry = entry,
                            viewModel = viewModel,
                            preserveFocusForMutation = ::preserveFocusForMutation,
                            onFocusedEntryChange = onFocusedEntryChange,
                            initialFocusRequester = firstItemFocusRequester.takeIf { index == 0 },
                            upFocusRequester = headerFocusRequester.takeIf {
                                linkFirstItemToChrome && index == 0
                            },
                            modifier = Modifier.width(370.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TvPersonalizedDiscoveryCard(
    entry: TvPersonalizedRailEntry,
    viewModel: AppViewModel,
    preserveFocusForMutation: () -> Unit,
    onFocusedEntryChange: (MediaEntry, Boolean) -> Unit,
    initialFocusRequester: FocusRequester?,
    upFocusRequester: FocusRequester?,
    modifier: Modifier = Modifier,
) {
    val item = entry.item
    var menuExpanded by remember(item.id) { mutableStateOf(false) }
    RouteModalActiveEffect(menuExpanded)
    val displayEntry = item.continuationDiscoveryEntry()
    val title = item.continuationTitle()
    val metadata = buildList {
        add(item.continuationActionLabel())
        add(entry.sectionTitle)
        item.continuationContext().takeIf(String::isNotBlank)?.let(::add)
    }.distinct().joinToString(" · ")
    val supportingText = item.continuationSupportingText()
    val onPlay = {
        when (item.primaryAction()) {
            ContinuationPrimaryAction.DETAILS -> viewModel.requestOpenFeedItemDetails(item)
            ContinuationPrimaryAction.PLAY -> viewModel.requestPlayFeedItem(item)
        }
    }
    val onViewDetails = { viewModel.requestOpenFeedItemDetails(item) }
    val onStartOver = { viewModel.requestStartOverFeedItem(item) }
    val onMarkWatched = {
        preserveFocusForMutation()
        viewModel.markFeedItemWatched(item)
    }
    val onRemove = {
        preserveFocusForMutation()
        viewModel.removeFeedItem(item)
    }
    val customActions = continuationAccessibilityActions(
        item = item,
        onViewDetails = onViewDetails,
        onStartOver = onStartOver,
        onMarkWatched = onMarkWatched,
        onRemove = onRemove,
        onRate = { rating ->
            if (rating == ContentRating.NOT_MY_THING && item.isRecommendation()) preserveFocusForMutation()
            viewModel.feedItemRatings.rate(item, rating)
        },
    )

    Box(modifier) {
        TvDiscoveryCard(
            entry = displayEntry,
            program = null,
            showTypeLabel = false,
            onFocusChanged = { focused -> onFocusedEntryChange(displayEntry, focused) },
            onClick = onPlay,
            onLongClick = { menuExpanded = true },
            journeyFocusKey = entry.focusKey,
            displayTitle = title,
            metadataOverride = metadata,
            supportingText = supportingText,
            customActions = customActions,
            initialFocusRequester = initialFocusRequester,
            upFocusRequester = upFocusRequester,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(TvPersonalizedRailTestTags.card(item.id)),
        )
        ContinuationActionsMenu(
            item = item,
            expanded = menuExpanded,
            onDismiss = { menuExpanded = false },
            onViewDetails = onViewDetails,
            onStartOver = onStartOver,
            onMarkWatched = onMarkWatched,
            onRemove = onRemove,
            modifier = Modifier.testTag(HomeTestTags.continuationMenu(item.id)),
            ratings = viewModel.feedItemRatings,
            onBeforeHide = { preserveFocusForMutation() },
        )
    }
}

internal fun FeedItem.continuationActionLabel(): String = when (continuationType) {
    FeedContinuationType.CONTINUE -> "CONTINUE"
    FeedContinuationType.NEXT -> "NEXT"
    FeedContinuationType.START -> if (isRecommendation() && RecommendationAction.PLAY in allowedActions) "PLAY" else "START"
    FeedContinuationType.REWATCH -> "REWATCH"
}

internal fun FeedItem.canStartOver(): Boolean =
    (media.type != ContentType.SERIES || episode != null) &&
        (continuationType == FeedContinuationType.REWATCH ||
            (continuationType != FeedContinuationType.START && (progress?.positionMs ?: media.resumePositionMs) > 0L))

internal fun FeedItem.canMarkWatched(): Boolean =
    hasRestorableWatchState() ||
        (isRecommendation() && RecommendationAction.ALREADY_WATCHED in allowedActions)

internal fun FeedItem.hasRestorableWatchState(): Boolean =
    progress != null ||
        media.resumePositionMs > 0L ||
        media.lastPlayedAt != null

internal fun FeedItem.feedAccessEntry(): MediaEntry =
    (parentSeries ?: media).copy(locked = media.locked || parentSeries?.locked == true)

internal fun FeedItem.continuationTitle(): String =
    (parentSeries?.takeIf { it.name.isNotBlank() } ?: media).mediaPresentation().displayTitle

internal fun FeedItem.continuationContext(
    presentation: MediaPresentation? = null,
    seriesTitle: String? = null,
    compactEpisodeLabel: Boolean = true,
): String = episode?.let { current ->
    val episodeTitle = presentation?.takeIf { it.rawTitle == current.name }?.displayTitle
        ?: providerTitleForDisplay(current.name)
    val parentTitle = parentSeries?.takeIf { it.name.isNotBlank() }?.let { series ->
        seriesTitle ?: series.mediaPresentation().displayTitle
    }
    episodeContextLabel(
        seasonNumber = current.seasonNumber,
        episodeNumber = current.episodeNumber,
        displayTitle = episodeTitle,
        seriesTitle = parentTitle,
        compact = compactEpisodeLabel,
    )
    // A film's facts carry its runtime, from the checkpoint when the catalog has none, as the
    // library cards (built from continuationDisplayEntry) already show it.
} ?: continuationDisplayEntry().cardSubtitle(program = null, presentation = presentation ?: media.mediaPresentation())

internal fun FeedItem.continuationProgressLabel(): String {
    val positionMs = progress?.positionMs ?: media.resumePositionMs
    val durationMs = progress?.durationMs?.takeIf { it > 0L }
        ?: episode?.durationMs?.takeIf { it > 0L }
        ?: media.durationMs?.takeIf { it > 0L }
    // A continuation's own reason ("Continue watching", "Next episode") only names its row; only a
    // recommendation's reason says something.
    val displayReason = if (continuationType == FeedContinuationType.START) personalizedReasonLabel() else ""
    // A film's context line (its card subtitle) already ends with the runtime, wherever the runtime
    // came from; say it once. Only an episode's caption names its runtime.
    val runtimeInContext = episode == null && !media.isLive && durationMs != null
    val runtime = durationMs?.takeUnless { runtimeInContext }
        ?.let { "${formatDuration(it)} ${if (episode == null) "movie" else "episode"}" }
    if (continuationType == FeedContinuationType.START && displayReason.isNotBlank()) {
        return listOfNotNull(displayReason, runtime).joinToString(" · ")
    }
    if (durationMs == null) {
        return if (positionMs > 0L) "Resume at ${formatDuration(positionMs)}" else displayReason
    }
    // A few seconds in (under 1% watched) reads like a title not yet started: no progress text.
    if (continuationType == FeedContinuationType.NEXT || positionMs <= 0L ||
        positionMs.toDouble() / durationMs < CONTINUATION_VISIBLE_PROGRESS
    ) {
        return runtime ?: displayReason
    }
    // Worded and rounded as Details says it ("2h 26m left"). The card's bar already shows how much
    // was watched, so the text doesn't repeat it as a percentage.
    return timeLeftLabel(durationMs - positionMs)
}

/** Below this share watched a card shows no progress, like a title not yet started. */
internal const val CONTINUATION_VISIBLE_PROGRESS = 0.01f

/** A continuation card's progress bar; none below [CONTINUATION_VISIBLE_PROGRESS]. */
internal fun MediaEntry.continuationCardProgress(): Float? =
    discoveryResumeFraction()?.takeIf { it >= CONTINUATION_VISIBLE_PROGRESS }

/**
 * A card's caption: its progress, or a recommendation's reason when it has none. An unstarted
 * continuation shows nothing rather than repeat its row's title.
 */
internal fun FeedItem.continuationSupportingText(): String = continuationProgressLabel().ifBlank {
    if (continuationType == FeedContinuationType.START) personalizedReasonLabel() else ""
}

/** Renders bounded structured reasons without ever interpolating a watched seed title. */
internal fun FeedItem.personalizedReasonLabel(): String = when (reasonCode) {
    dev.mohamed.openiptv.domain.RecommendationReasonCode.BECAUSE_YOU_WATCHED ->
        "Inspired by your viewing history"
    dev.mohamed.openiptv.domain.RecommendationReasonCode.BECAUSE_GENRE ->
        reasonParameter("genre")?.let { genre -> "Because you enjoy $genre" } ?: "Based on genres you watch"
    dev.mohamed.openiptv.domain.RecommendationReasonCode.SHARED_CAST ->
        reasonParameter("person")?.let { person -> "Featuring $person" } ?: "With cast you have enjoyed"
    dev.mohamed.openiptv.domain.RecommendationReasonCode.TOP_IN_GENRE ->
        reasonParameter("genre")?.let { genre -> "Top pick in $genre" } ?: "Top pick in a genre you watch"
    dev.mohamed.openiptv.domain.RecommendationReasonCode.NEW_FOR_YOU -> "A recent release to discover"
    dev.mohamed.openiptv.domain.RecommendationReasonCode.HIDDEN_GEM -> "Highly rated and less familiar"
    dev.mohamed.openiptv.domain.RecommendationReasonCode.EXPLORE -> "A different pick to explore"
    dev.mohamed.openiptv.domain.RecommendationReasonCode.EDITORIAL -> "Hand-picked from your catalog"
    dev.mohamed.openiptv.domain.RecommendationReasonCode.DIVERSE_POPULAR ->
        "Popular picks across your catalog"
    null -> reason.takeUnless { raw -> raw.trimStart().startsWith("because you watched", ignoreCase = true) }
        .orEmpty()
        .ifBlank { if (reason.isBlank()) "" else "Inspired by your viewing history" }
}

private fun FeedItem.reasonParameter(name: String): String? = reasonParameters[name]
    ?.trim()
    ?.takeIf { value -> value.isNotEmpty() && value.length <= 80 && value.none(Char::isISOControl) }

internal fun FeedItem.continuationDisplayEntry(): MediaEntry {
    val positionMs = progress?.positionMs ?: media.resumePositionMs
    val durationMs = progress?.durationMs?.takeIf { it > 0L } ?: media.durationMs
    return media.copy(resumePositionMs = positionMs, durationMs = durationMs)
}

/**
 * Keeps the playable episode identity and stream while presenting its parent-series artwork and
 * title in discovery surfaces. This lets a focused recommendation preview the exact episode
 * without making the hero look like a disconnected episode file.
 */
internal fun FeedItem.continuationDiscoveryEntry(seriesTitle: String? = null): MediaEntry {
    val playable = continuationDisplayEntry()
    val series = parentSeries ?: return playable
    return playable.copy(
        locked = playable.locked || series.locked,
        name = seriesTitle ?: continuationTitle(),
        logoUrl = series.logoUrl.ifBlank { playable.logoUrl },
        backdropUrl = series.backdropUrl.ifBlank { playable.backdropUrl },
        plot = series.plot.ifBlank { playable.plot },
        cast = series.cast.ifBlank { playable.cast },
        director = series.director.ifBlank { playable.director },
        genre = series.genre.ifBlank { playable.genre },
        releaseDate = series.releaseDate.ifBlank { playable.releaseDate },
        year = series.year ?: playable.year,
        rating = series.rating ?: playable.rating,
    )
}

internal fun rowOpensPlayer(row: HomeRow, entry: MediaEntry): Boolean = entry.isLive || row.directPlay

@Composable
fun HomeRowsScreen(
    title: String,
    rows: List<HomeRow>,
    viewModel: AppViewModel,
    loading: Boolean = false,
    programs: Map<String, List<Program>> = emptyMap(),
    error: String? = null,
    onRetry: () -> Unit = {},
    previewMode: PreviewMode = PreviewMode.OFF,
    resetKey: Any? = title,
    accountBoundaryEpoch: Long = 0L,
) {
    if (LocalAppDeviceClass.current.isTelevision) {
        TvHomeRowsBrowse(
            title = title,
            rows = rows,
            programs = programs,
            loading = loading,
            error = error,
            previewMode = previewMode,
            onRetry = onRetry,
            viewModel = viewModel,
            resetKey = resetKey,
            modifier = Modifier.fillMaxSize(),
            accountBoundaryEpoch = accountBoundaryEpoch,
        )
        return
    }
    if (loading && rows.isEmpty()) {
        ContentFocusLoadingPane("Loading ${title.lowercase()}")
        return
    }
    if (error != null && rows.isEmpty()) {
        ContentFocusEmptyState("$title failed", error, Modifier.fillMaxSize()) { focusModifier ->
            FilledTonalButton(onClick = onRetry, modifier = focusModifier) {
                Text("Retry")
            }
        }
        return
    }
    if (rows.isEmpty()) {
        ContentFocusEmptyState(title, "Nothing has been added here yet.", Modifier.fillMaxSize())
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        item(contentType = "row-screen-title") { SectionTitle(title) }
        if (loading || error != null) {
            item(key = "row-screen-refresh-status", contentType = "refresh-status") {
                InlineRefreshStatus(loading, error, onRetry)
            }
        }
        lazyItemsIndexed(rows, key = { _, row -> row.title }, contentType = { _, _ -> "home-row" }) { index, row -> MediaRow(row, programs, viewModel, focusFirstItem = index == 0) }
    }
}

@Composable
internal fun InlineRefreshStatus(
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!loading && error == null) return
    val tag = if (error == null) RefreshStatusTestTags.Loading else RefreshStatusTestTags.Error
    OutlinedCard(
        modifier
            .fillMaxWidth()
            .semantics {
                liveRegion = LiveRegionMode.Polite
                if (error != null) this.error(error)
            }
            .testTag(tag),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (error == null) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Refreshing…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Icon(Icons.Rounded.Error, null, tint = MaterialTheme.colorScheme.error)
                Text(error, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                FilledTonalButton(
                    onClick = onRetry,
                    modifier = Modifier.testTag(RefreshStatusTestTags.Retry),
                ) {
                    Icon(Icons.Rounded.Refresh, null)
                    Text("Retry", Modifier.padding(start = 8.dp))
                }
            }
        }
    }
}

@Composable
internal fun Modifier.contentFocusTarget(
    enabled: Boolean = true,
    targetRequester: FocusRequester? = null,
    requestInitialFocus: Boolean = false,
): Modifier {
    if (!enabled) return this
    val signal = LocalContentFocusSignal.current
    val requester = targetRequester ?: remember { FocusRequester() }
    var handledSignal by remember { mutableIntStateOf(signal) }
    var initialFocusHandled by remember { mutableStateOf(false) }
    LaunchedEffect(signal, requestInitialFocus) {
        val signalChanged = signal != handledSignal
        handledSignal = signal
        val handleInitialFocus = requestInitialFocus && !initialFocusHandled
        if (handleInitialFocus) initialFocusHandled = true
        if ((signalChanged && signal > 0) || handleInitialFocus) {
            repeat(3) {
                withFrameNanos { }
                if (runCatching { requester.requestFocus() }.getOrDefault(false)) {
                    return@LaunchedEffect
                }
            }
        }
    }
    return focusRequester(requester)
}

/** Returns route controls to the selected TV tab, rather than the geometrically nearest tab. */
@Composable
internal fun Modifier.returnFocusToTelevisionNavigation(
    downRequester: FocusRequester? = null,
): Modifier {
    val navigationRequester = LocalTelevisionNavigationFocusRequester.current
    if (navigationRequester == null && downRequester == null) return this
    return focusProperties {
        navigationRequester?.let { up = it }
        downRequester?.let { down = it }
    }
}

@Composable
internal fun ContentFocusLoadingPane(label: String, modifier: Modifier = Modifier) {
    ContentFocusStatusPane(modifier) {
        LoadingPane(label)
    }
}

@Composable
internal fun ContentFocusEmptyState(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: (@Composable (Modifier) -> Unit)? = null,
) {
    if (action == null) {
        ContentFocusStatusPane(modifier) {
            EmptyState(title, body, Modifier.fillMaxSize())
        }
        return
    }
    val focusEnabled = LocalAppDeviceClass.current.usesSideNavigation
    EmptyState(title, body, modifier.fillMaxSize()) {
        action(
            Modifier.televisionActionFocusOutline().contentFocusTarget(
                enabled = focusEnabled,
                requestInitialFocus = focusEnabled,
            ),
        )
    }
}

@Composable
private fun ContentFocusStatusPane(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val focusEnabled = LocalAppDeviceClass.current.usesSideNavigation
    var focused by remember { mutableStateOf(false) }
    Surface(
        modifier = modifier
            .fillMaxSize()
            .contentFocusTarget(
                enabled = focusEnabled,
                requestInitialFocus = focusEnabled,
            )
            .focusable(focusEnabled)
            .onFocusChanged { focused = it.isFocused }
            .testTag(ContentFocusTestTags.PassivePane),
        shape = RoundedCornerShape(8.dp),
        color = Color.Transparent,
        border = if (focusEnabled && focused) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        content()
    }
}

@Composable
fun LibraryScreen(
    state: LibraryState,
    continuationFeed: ContinuationFeedState,
    viewModel: AppViewModel,
    footballFixtures: FootballFixturesState = FootballFixturesState(),
    previewMode: PreviewMode = PreviewMode.WIFI_ONLY,
    providerLabels: Map<Long, String> = emptyMap(),
    canonicalProviderIds: Map<Long, Long> = emptyMap(),
    accountBoundaryEpoch: Long = 0L,
    /** Kids viewer: live picks come only from the Kids recommendation policy. */
    kidsViewer: Boolean = false,
    /** The TV Movies or Series tab's recommendation rows; null keeps the catalog layout. */
    browseFeed: BrowseFeedState? = null,
    /** The genre rail beside those rows; shown only with them. */
    genres: LibraryGenresState? = null,
    /** Multiview opens several streams; false when every account in view allows one. */
    secondStreamActionsAvailable: Boolean = true,
) {
    val deviceClass = LocalAppDeviceClass.current
    val usesTvDiscovery = deviceClass.isTelevision
    val openMultiView: (() -> Unit)? = if (secondStreamActionsAvailable) ({ viewModel.openMultiView() }) else null
    val categoryPrefixOptions = remember(state.type, state.categories, providerLabels, canonicalProviderIds) {
        if (state.type == ContentType.LIVE) {
            libraryCategoryPrefixOptions(state.categories, providerLabels, canonicalProviderIds)
        } else {
            emptyList()
        }
    }
    val displayedState = remember(state, canonicalProviderIds) {
        state.filteredByCategoryPrefix(canonicalProviderIds)
    }
    val favoriteRow = remember(displayedState) {
        if (shouldShowLibraryFavoritesShelf(displayedState)) {
            HomeRow(
                title = libraryFavoriteShelfTitle(displayedState.type),
                items = displayedState.favoriteItems,
            )
        } else {
            null
        }
    }
    val favoriteFocusKeys = remember(favoriteRow) {
        favoriteRow?.items?.map { entry -> "${favoriteRow.title}:${entry.id}" }.orEmpty()
    }
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val pendingFocusRestore = journeyRouteKey?.let { journeyState?.pendingFocusRestore(it) }
    val showsPersonalizedFeed = shouldShowTvLibraryPersonalizedShelf(state.type, state.filter)
    // Matches link verified channels from any collection, so they stay above a chosen one.
    val showsFootballFixtures = state.type == ContentType.LIVE &&
        state.filter.query.isBlank() && state.filter.categoryRemoteId == null
    val visibleFootballFixtures = if (showsFootballFixtures) footballFixtures.items else emptyList()
    val footballFocusKeys = visibleFootballFixtures.map { fixture ->
        "fixture:${fixture.providerId}:${fixture.id.length}:${fixture.id}"
    }
    val personalizedSections = remember(showsPersonalizedFeed, continuationFeed.sections, state.type) {
        if (showsPersonalizedFeed) {
            continuationFeed.sections.forLibraryType(state.type)
        } else {
            emptyList()
        }
    }
    val personalizedFocusKeys = remember(
        usesTvDiscovery,
        personalizedSections,
    ) {
        if (usesTvDiscovery) {
            // The TV renderer owns its prepared shelves and focus graph. Building a second
            // graph here parsed every recommendation title on Main before that worker began.
            emptyList()
        } else {
            personalizedSections.flatMap { section ->
                section.items.map { item -> "continuation:${item.tvPersonalizedFocusKey()}" }
            }
        }
    }
    val personalizedShelves = remember(
        usesTvDiscovery,
        personalizedSections,
    ) {
        if (usesTvDiscovery) {
            emptyList()
        } else {
            personalizedSections.map { section ->
                BrowseFocusShelf(
                    key = "continuation:${section.id}",
                    itemKeys = section.items.map { item -> "continuation:${item.tvPersonalizedFocusKey()}" },
                )
            }
        }
    }
    val browseShelves = remember(
        usesTvDiscovery,
        favoriteRow,
        favoriteFocusKeys,
        personalizedShelves,
        displayedState.type,
        displayedState.items,
        visibleFootballFixtures,
    ) {
        if (usesTvDiscovery) {
            emptyList()
        } else {
            listOfNotNull(
                favoriteRow?.let {
                    BrowseFocusShelf(
                        key = "favorites:${displayedState.type.name.lowercase()}",
                        itemKeys = favoriteFocusKeys,
                    )
                },
            ) + personalizedShelves + listOfNotNull(
                visibleFootballFixtures
                    .takeIf(List<FootballFixture>::isNotEmpty)
                    ?.let { fixtures ->
                        BrowseFocusShelf(
                            key = "football-fixtures",
                            itemKeys = fixtures.map { fixture ->
                                "fixture:${fixture.providerId}:${fixture.id.length}:${fixture.id}"
                            },
                        )
                    },
                displayedState.items
                    .takeIf(List<MediaEntry>::isNotEmpty)
                    ?.let { items ->
                        BrowseFocusShelf(
                            key = "catalog:${displayedState.type.name.lowercase()}",
                            itemKeys = items.map(MediaEntry::id),
                        )
                    },
            )
        }
    }
    if (!usesTvDiscovery) {
        LaunchedEffect(
            state.loading,
            displayedState.items,
            favoriteFocusKeys,
            personalizedFocusKeys,
            footballFocusKeys,
            pendingFocusRestore,
            journeyRouteKey,
        ) {
            if (state.loading) return@LaunchedEffect
            val routeKey = journeyRouteKey ?: return@LaunchedEffect
            val focusKey = pendingFocusRestore ?: return@LaunchedEffect
            if (
                displayedState.items.none { it.id == focusKey } &&
                focusKey !in favoriteFocusKeys &&
                focusKey !in personalizedFocusKeys &&
                focusKey !in footballFocusKeys
            ) {
                journeyState?.fallbackFocusRestore(
                    routeKey,
                    favoriteFocusKeys.firstOrNull() ?: personalizedFocusKeys.firstOrNull() ?:
                        footballFocusKeys.firstOrNull() ?:
                        displayedState.items.firstOrNull()?.id ?: LIBRARY_HEADER_FOCUS_KEY,
                )
            }
        }
        ReconcileBrowseFocusShelvesEffect(
            shelves = browseShelves,
            resolveMissingTarget = !continuationFeed.loading,
        )
    }
    val gridMinWidth = libraryGridMinWidth(state.type, deviceClass)
    val header: @Composable () -> Unit = {
        Column {
            LibraryHeader(
                type = state.type,
                itemCount = displayedState.items.size,
                hasMore = state.nextCursor != null,
                query = state.filter.query,
                sortMode = state.filter.sortMode,
                categories = displayedState.categories,
                categoryPrefixOptions = categoryPrefixOptions,
                selectedCategoryPrefix = state.categoryPrefix,
                showHiddenChannels = state.filter.showHidden,
                selectedCategoryRemoteId = state.filter.categoryRemoteId,
                selectedCategoryProviderId = state.filter.categoryProviderId,
                onQueryChange = viewModel::setLibraryQuery,
                onSortChange = viewModel::setLibrarySort,
                onSelectCategory = viewModel::setLibraryCategory,
                onSelectCategoryPrefix = viewModel::setLibraryCategoryPrefix,
                onShowHiddenChannelsChange = viewModel::setLibraryShowHidden,
                onOpenMultiView = openMultiView,
            )
            if (state.loadedRequest != null && (state.loading || state.error != null)) {
                InlineRefreshStatus(state.loading, state.error, viewModel::retryLibrary)
            }
        }
    }

    val hasPersonalizedContent = personalizedSections.isNotEmpty()
    val hasPublishedSnapshot = state.loadedRequest != null || favoriteRow != null ||
        hasPersonalizedContent || visibleFootballFixtures.isNotEmpty()
    if (usesTvDiscovery) {
        val discoveryPreview = rememberDiscoveryPreviewCoordinator(
            mode = previewMode,
            resolvePlayback = viewModel::resolveDiscoveryPreviewPlayback,
            onQualityObserved = viewModel::recordPreviewVideoQuality,
        )
        TvLibraryGenreBrowse(
            type = state.type,
            // Genres sit beside the recommendation rows only, like the rows themselves.
            genres = genres?.takeIf { state.type in TV_RECOMMENDATION_ROW_TYPES && browseFeed?.supported == true },
            kidsViewer = kidsViewer,
            onSelectGenre = { genre -> viewModel.selectLibraryGenre(state.type, genre) },
            onLoadMore = { viewModel.loadMoreLibraryGenre(state.type) },
            onRetry = { viewModel.retryLibraryGenre(state.type) },
            onOpenEntry = { entry -> viewModel.openDetails(entry.id) },
            modifier = Modifier.fillMaxSize(),
        ) {
            TvLibraryBrowse(
                state = displayedState,
                accountBoundaryEpoch = accountBoundaryEpoch,
                kidsViewer = kidsViewer,
                browseFeed = browseFeed,
                onEnsureBrowseFeed = { viewModel.ensureBrowseFeed(state.type) },
                footballFixtures = visibleFootballFixtures,
                footballFixturesLoading = showsFootballFixtures && footballFixtures.loading,
                footballFixturesError = footballFixtures.error.takeIf { showsFootballFixtures },
                personalizedSections = personalizedSections,
                personalizedLoading = continuationFeed.loading,
                personalizedError = continuationFeed.error ?: continuationFeed.loadMoreError,
                personalizedHasMore = continuationFeed.nextCursor != null,
                personalizedLoadingMore = continuationFeed.loadingMore,
                showPersonalizedShelf = showsPersonalizedFeed,
                previewCoordinator = discoveryPreview,
                onSortChange = viewModel::setLibrarySort,
                onSelectCategory = viewModel::setLibraryCategory,
                categoryPrefixOptions = categoryPrefixOptions,
                selectedCategoryPrefix = state.categoryPrefix,
                onSelectCategoryPrefix = viewModel::setLibraryCategoryPrefix,
                onShowHiddenChannelsChange = viewModel::setLibraryShowHidden,
                onRetryLibrary = viewModel::retryLibrary,
                onRetryPersonalized = if (continuationFeed.loadMoreError != null) {
                    viewModel::loadMorePersonalizedFeed
                } else {
                    viewModel::retryContinuationFeed
                },
                onLoadMorePersonalized = viewModel::loadMorePersonalizedFeed,
                onOpenEntry = { entry ->
                    if (entry.isLive) viewModel.requestPlay(entry) else viewModel.openDetails(entry.id)
                },
                onOpenMultiView = openMultiView,
                onLoadMore = viewModel::loadMoreLibrary,
                viewModel = viewModel,
                providerLabels = providerLabels,
                canonicalProviderIds = canonicalProviderIds,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else if (state.error != null && displayedState.items.isEmpty() && !hasPublishedSnapshot) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = utilityScreenHorizontalPadding(deviceClass)),
        ) {
            header()
            ContentFocusEmptyState("Library failed", state.error, Modifier.fillMaxSize()) { focusModifier ->
                FilledTonalButton(
                    onClick = viewModel::retryLibrary,
                    modifier = focusModifier.testTag(LibraryScreenTestTags.Retry),
                ) {
                    Text("Retry")
                }
            }
        }
    } else if (state.loading && displayedState.items.isEmpty() && !hasPublishedSnapshot) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = utilityScreenHorizontalPadding(deviceClass)),
        ) {
            header()
            LoadingPane("Loading ${state.type.displayName().lowercase()}")
        }
    } else if (displayedState.items.isEmpty() && !hasPublishedSnapshot) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = utilityScreenHorizontalPadding(deviceClass)),
        ) {
            header()
            EmptyState("No results", "Try another category, search term, or provider.", Modifier.fillMaxSize())
        }
    } else {
        MediaGrid(
            entries = displayedState.items,
            programs = state.programs,
            columnsMinWidth = gridMinWidth,
            resetKey = Triple(state.type, state.filter, state.categoryPrefix),
            modifier = Modifier.fillMaxSize().focusGroup(),
            header = {
                item(
                    key = "library-header",
                    span = { GridItemSpan(maxLineSpan) },
                    contentType = "library-header",
                ) {
                    header()
                }
                favoriteRow?.let { row ->
                    item(
                        key = "library-favorites:${displayedState.type.name.lowercase()}",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "library-favorites",
                    ) {
                        MediaRow(row, state.programs, viewModel)
                    }
                }
                if (showsPersonalizedFeed && (continuationFeed.error != null || (continuationFeed.loading && !state.loading))) {
                    item(
                        key = "library-personalized-status",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "refresh-status",
                    ) {
                        InlineRefreshStatus(
                            loading = continuationFeed.loading,
                            error = continuationFeed.error,
                            onRetry = viewModel::retryContinuationFeed,
                        )
                    }
                }
                if (showsFootballFixtures && (footballFixtures.error != null || (footballFixtures.loading && !state.loading))) {
                    item(
                        key = "library-football-status",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "refresh-status",
                    ) {
                        InlineRefreshStatus(
                            loading = footballFixtures.loading,
                            error = footballFixtures.error,
                            onRetry = viewModel::retryLibrary,
                        )
                    }
                }
                personalizedSections.forEach { section ->
                    item(
                        key = "library-continuation:${section.id}",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "continuation-row",
                    ) {
                        ContinuationRow(
                            section = section,
                            viewModel = viewModel,
                            focusFirstItem = false,
                        )
                    }
                }
                if (visibleFootballFixtures.isNotEmpty()) {
                    item(
                        key = "library-football-fixtures",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "football-fixtures",
                    ) {
                        FootballFixturesRow(
                            fixtures = visibleFootballFixtures,
                            onFixtureClick = viewModel::openMatchCenter,
                            onViewAll = { viewModel.navigateRoot(AppRoute.Sports) },
                        )
                    }
                }
            },
            footer = {
                if (
                    displayedState.items.isEmpty() && favoriteRow == null &&
                    !hasPersonalizedContent && visibleFootballFixtures.isEmpty()
                ) {
                    item(
                        key = "library-empty",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "library-empty",
                    ) {
                        EmptyState(
                            "No results",
                            "Try another category, search term, or provider.",
                            Modifier.fillMaxWidth().heightIn(min = 240.dp),
                        )
                    }
                }
                if (state.nextCursor != null) {
                    item(
                        key = "library-load-more",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "library-load-more",
                    ) {
                        LibraryLoadMoreFooter(
                            loading = state.loadingMore,
                            error = state.loadMoreError,
                            onLoadMore = viewModel::loadMoreLibrary,
                        )
                    }
                }
            },
            onEntryClick = { entry -> if (entry.isLive) viewModel.requestPlay(entry) else viewModel.openDetails(entry.id) },
            onEntryHiddenChange = { entry, hidden -> viewModel.setChannelHidden(entry.id, hidden) },
        )
    }
}

@Composable
private fun LibraryHeader(
    type: ContentType,
    itemCount: Int,
    hasMore: Boolean,
    query: String,
    sortMode: SortMode,
    categories: List<Category>,
    categoryPrefixOptions: List<LibraryCategoryPrefixOption>,
    selectedCategoryPrefix: LibraryCategoryPrefix?,
    showHiddenChannels: Boolean,
    selectedCategoryRemoteId: String?,
    selectedCategoryProviderId: Long?,
    onQueryChange: (String) -> Unit,
    onSortChange: (SortMode) -> Unit,
    onSelectCategory: (Category?) -> Unit,
    onSelectCategoryPrefix: (LibraryCategoryPrefix?) -> Unit,
    onShowHiddenChannelsChange: (Boolean) -> Unit,
    onOpenMultiView: (() -> Unit)?,
) {
    val deviceClass = LocalAppDeviceClass.current
    Column(Modifier.fillMaxWidth()) {
        if (deviceClass.isTelevision) {
            LibraryTelevisionTitleRow(type, itemCount, hasMore, onOpenMultiView)
        } else {
            SectionTitle(type.displayName(), if (hasMore) "$itemCount loaded" else "$itemCount items", action = {
                if (type == ContentType.LIVE && onOpenMultiView != null) {
                    FilledTonalButton(onClick = onOpenMultiView) {
                        Icon(Icons.Rounded.GridView, null)
                        Text("Multiview", Modifier.padding(start = 8.dp))
                    }
                }
            })
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchTextField(
                value = query,
                onValueChange = onQueryChange,
                label = "Search ${type.displayName().lowercase()}",
                modifier = Modifier
                    .padding(vertical = searchControlVerticalPadding(deviceClass))
                    .browseJourneyFocusTarget(LIBRARY_HEADER_FOCUS_KEY)
                    .contentFocusTarget()
                    .weight(1f),
                testTag = SearchTestTags.LibraryQuery,
            )
            SortSelector(sortMode, onSortChange, compact = deviceClass.isTelevision)
        }
        if (type == ContentType.LIVE) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HiddenChannelVisibilityToggle(
                    showHidden = showHiddenChannels,
                    onShowHiddenChange = onShowHiddenChannelsChange,
                )
                LibraryCategoryPrefixSelector(
                    options = categoryPrefixOptions,
                    selected = selectedCategoryPrefix,
                    onSelect = onSelectCategoryPrefix,
                    modifier = Modifier.widthIn(max = libraryCategoryChipLabelMaxWidth(deviceClass)),
                )
            }
        }
        if (shouldShowLibraryCategoryRow(deviceClass, categories)) {
            LibraryCategoryRow(
                categories = categories,
                selectedCategoryRemoteId = selectedCategoryRemoteId,
                selectedCategoryProviderId = selectedCategoryProviderId,
                onSelectCategory = onSelectCategory,
            )
        }
    }
}

@Composable
private fun LibraryTelevisionTitleRow(
    type: ContentType,
    itemCount: Int,
    hasMore: Boolean,
    onOpenMultiView: (() -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            type.displayName(),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (hasMore) "$itemCount loaded" else "$itemCount items",
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (type == ContentType.LIVE && onOpenMultiView != null) {
            FilledTonalButton(onClick = onOpenMultiView) {
                Icon(Icons.Rounded.GridView, null)
                Text("Multiview", Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
private fun LibraryLoadMoreFooter(
    loading: Boolean,
    error: String?,
    onLoadMore: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (error != null) {
            Text(
                error,
                modifier = Modifier
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        this.error(error)
                    }
                    .testTag(LibraryScreenTestTags.LoadMoreError),
                color = MaterialTheme.colorScheme.error,
            )
        }
        FilledTonalButton(
            // Retain keyboard/remote focus while paging. The view model also rejects duplicate
            // requests, but guarding here avoids dispatching redundant click callbacks.
            onClick = { if (!loading) onLoadMore() },
            modifier = Modifier.testTag(LibraryScreenTestTags.LoadMore),
        ) {
            if (loading) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Loading…", Modifier.padding(start = 8.dp))
            } else {
                Text(if (error == null) "Load more" else "Try again")
            }
        }
        Text(
            "Search or choose a category to narrow large catalogues.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
internal fun LibraryCategoryRow(
    categories: List<Category>,
    selectedCategoryRemoteId: String?,
    selectedCategoryProviderId: Long? = null,
    onSelectCategory: (Category?) -> Unit,
    modifier: Modifier = Modifier,
    firstItemModifier: Modifier = Modifier,
    itemFocusModifier: Modifier = Modifier,
) {
    val deviceClass = LocalAppDeviceClass.current
    val rowState = rememberLazyListState()
    Box(modifier) {
        LazyRow(
            state = rowState,
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup()
                .testTag(LibraryCategoryRowTestTags.Row),
            contentPadding = PaddingValues(
                horizontal = if (deviceClass.isTelevision) 38.dp else 0.dp,
                vertical = if (deviceClass.isTelevision) 0.dp else 12.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                FilterChip(
                    selected = selectedCategoryRemoteId == null,
                    onClick = { onSelectCategory(null) },
                    modifier = itemFocusModifier
                        .televisionActionFocusOutline(radius = 8.dp)
                        .then(firstItemModifier)
                        .testTag(LibraryCategoryRowTestTags.All),
                    label = { Text("All") },
                )
            }
            lazyItems(categories, key = { "${it.providerId}:${it.remoteId}:${it.type}" }, contentType = { "category-chip" }) { category ->
                FilterChip(
                    selected = selectedCategoryRemoteId == category.remoteId &&
                        (selectedCategoryProviderId == null || selectedCategoryProviderId == category.providerId),
                    onClick = { onSelectCategory(category) },
                    modifier = itemFocusModifier
                        .televisionActionFocusOutline(radius = 8.dp)
                        .testTag(LibraryCategoryRowTestTags.category(category.providerId, category.remoteId)),
                    label = {
                        Text(
                            category.libraryControlLabel(),
                            modifier = Modifier.widthIn(max = libraryCategoryChipLabelMaxWidth(deviceClass)),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = if (category.locked) ({ Icon(Icons.Rounded.Lock, null, Modifier.size(16.dp)) }) else null,
                )
            }
        }
        if (deviceClass.isTelevision) {
            Box(Modifier.matchParentSize()) {
                if (rowState.canScrollBackward) {
                    LibraryCategoryOverflowCue(atStart = true, modifier = Modifier.align(Alignment.CenterStart))
                }
                if (rowState.canScrollForward) {
                    LibraryCategoryOverflowCue(atStart = false, modifier = Modifier.align(Alignment.CenterEnd))
                }
            }
        }
    }
}

@Composable
private fun LibraryCategoryOverflowCue(
    atStart: Boolean,
    modifier: Modifier = Modifier,
) {
    val layoutDirection = LocalLayoutDirection.current
    val opaqueAtLeft = (atStart && layoutDirection == LayoutDirection.Ltr) ||
        (!atStart && layoutDirection == LayoutDirection.Rtl)
    val background = MaterialTheme.colorScheme.background.copy(alpha = .94f)
    val gradient = if (opaqueAtLeft) {
        listOf(background, Color.Transparent)
    } else {
        listOf(Color.Transparent, background)
    }
    Box(
        modifier = modifier
            .width(38.dp)
            .fillMaxHeight()
            .background(Brush.horizontalGradient(gradient))
            .testTag(
                if (atStart) {
                    LibraryCategoryRowTestTags.StartOverflow
                } else {
                    LibraryCategoryRowTestTags.EndOverflow
                },
            ),
        contentAlignment = if (atStart) Alignment.CenterStart else Alignment.CenterEnd,
    ) {
        Icon(
            imageVector = if (atStart) {
                Icons.AutoMirrored.Rounded.ArrowBack
            } else {
                Icons.AutoMirrored.Rounded.ArrowForward
            },
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .82f),
        )
    }
}

@Composable
internal fun LibraryCategoryPrefixSelector(
    options: List<LibraryCategoryPrefixOption>,
    selected: LibraryCategoryPrefix?,
    onSelect: (LibraryCategoryPrefix?) -> Unit,
    modifier: Modifier = Modifier,
    allLabel: String = "All prefixes",
    selectedLabel: (String) -> String = { label -> "Prefix: $label" },
) {
    if (options.isEmpty() && selected == null) return
    var expanded by remember { mutableStateOf(false) }
    RouteModalActiveEffect(expanded)
    val currentLabel = options.firstOrNull { option -> option.selection == selected }?.label
        ?: selected?.value
        ?: allLabel
    val buttonLabel = if (selected == null) allLabel else selectedLabel(currentLabel)
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = modifier
                .televisionActionFocusOutline()
                .semantics {
                    contentDescription = "Category prefix"
                    stateDescription = currentLabel
                }
                .testTag(LibraryCategoryPrefixTestTags.Selector),
        ) {
            Text(buttonLabel, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, modifier = Modifier.size(20.dp))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.consumeTvModalEscapingKeys(onBack = { expanded = false }),
        ) {
            AppMenuItem(
                text = { Text(allLabel) },
                onClick = {
                    expanded = false
                    onSelect(null)
                },
                modifier = Modifier.testTag(LibraryCategoryPrefixTestTags.All),
            )
            options.forEach { option ->
                AppMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        expanded = false
                        onSelect(option.selection)
                    },
                    modifier = Modifier.testTag(LibraryCategoryPrefixTestTags.option(option.selection)),
                )
            }
        }
    }
}

@Composable
internal fun HiddenChannelVisibilityToggle(
    showHidden: Boolean,
    onShowHiddenChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        selected = showHidden,
        onClick = { onShowHiddenChange(!showHidden) },
        label = { Text("Show hidden") },
        leadingIcon = {
            Icon(
                if (showHidden) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
        },
        modifier = modifier
            .semantics {
                contentDescription = "Show hidden Live TV channels"
                stateDescription = if (showHidden) "On" else "Off"
            }
            .testTag(LibraryScreenTestTags.ShowHiddenChannels),
    )
}

@Composable
internal fun HiddenChannelActionsMenu(
    entry: MediaEntry,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onHiddenChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** Other copies of this channel (Live TV browse shows one card per channel). */
    otherVersions: List<MediaEntry> = emptyList(),
    onPlayVersion: (MediaEntry) -> Unit = {},
) {
    val deviceClass = LocalAppDeviceClass.current
    val nextHidden = !entry.userHidden
    val cancelFocusRequester = remember { FocusRequester() }
    LaunchedEffect(expanded, deviceClass) {
        if (!expanded || !deviceClass.isTelevision) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { cancelFocusRequester.requestFocus() }.getOrDefault(false)) {
                return@LaunchedEffect
            }
        }
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier.consumeTvModalEscapingKeys(onBack = onDismiss),
    ) {
        if (deviceClass.isTelevision) {
            AppMenuItem(
                text = { Text("Cancel") },
                leadingIcon = { Icon(Icons.Rounded.Clear, contentDescription = null) },
                onClick = onDismiss,
                modifier = Modifier
                    .focusRequester(cancelFocusRequester)
                    .testTag(LibraryScreenTestTags.hiddenChannelCancel(entry.id)),
            )
        }
        AppMenuItem(
            text = { Text(if (nextHidden) "Hide channel" else "Unhide channel") },
            leadingIcon = {
                Icon(
                    if (nextHidden) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = null,
                )
            },
            onClick = {
                onDismiss()
                onHiddenChange(nextHidden)
            },
            modifier = Modifier.testTag(LibraryScreenTestTags.hiddenChannelAction(entry.id)),
        )
        otherVersions.forEach { version ->
            AppMenuItem(
                text = {
                    val quality = version.mediaTechnicalInfo()?.qualityBadgeLabel
                    Text(
                        if (quality == null) version.name else "${version.name} · $quality",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = { Icon(Icons.Rounded.PlayArrow, contentDescription = null) },
                onClick = {
                    onDismiss()
                    onPlayVersion(version)
                },
            )
        }
    }
}

internal fun hiddenChannelAccessibilityAction(
    entry: MediaEntry,
    onHiddenChange: (Boolean) -> Unit,
): CustomAccessibilityAction = CustomAccessibilityAction(
    if (entry.userHidden) "Unhide channel" else "Hide channel",
) {
    onHiddenChange(!entry.userHidden)
    true
}

internal fun Category.libraryControlLabel(): String {
    val group = groupName.viewerCollectionLabel()
    val categoryLabel = displayLabel.viewerCollectionLabel()
    val groupedLabel = if (group.isBlank() || group.equals(categoryLabel, ignoreCase = true)) {
        categoryLabel
    } else {
        "$group · $categoryLabel"
    }
    return prefix.takeIf(String::isNotBlank)
        ?.let { "$groupedLabel · ${it.viewerCollectionLabel()}" }
        ?: groupedLabel
}

/** Keeps provider taxonomy and technical suffixes out of collection headings. */
internal fun String.viewerCollectionLabel(): String {
    val original = trim()
    // Providers decorate names with Unicode superscripts ("⁴ᴷ ³⁸⁴⁰ᴾ ᴰᵒˡᵇʸ ⱽᶦˢᶦᵒⁿ"). Read them as
    // the plain letters they stand for, so the technical tags below can be recognised.
    val plain = Normalizer.normalize(original, Normalizer.Form.NFKC)
        .replace('\u026A', 'I')
        .replace(collectionWhitespaceRegex, " ")
        .trim()
    val clean = plain
        .replace(collectionTechnicalPrefixRegex, "")
        .replace(collectionTechnicalSuffixRegex, "")
        .trim()
        .ifBlank { plain }
    if (clean == plain || clean.any(Char::isLowerCase)) return clean
    return clean.split(' ').joinToString(" ") { word ->
        if (word in collectionAcronyms) word
        else word.lowercase(Locale.ROOT).replaceFirstChar(Char::titlecase)
    }
}

private const val COLLECTION_TECHNICAL_TOKEN =
    // "Dolby" alone is not a tag: a category named only "4K 3840P DOLBY AUDIO" reads "Dolby Audio".
    "8K|4K|UHD|FHD|HD|SD|3840P|2160P|1080P|720P|DOLBY\\s+(?:VISION|AUDIO|ATMOS)|ATMOS|HDR10\\+?|HDR"
private val collectionWhitespaceRegex = Regex("\\s+")
private val collectionTechnicalPrefixRegex = Regex(
    "^(?:(?:$COLLECTION_TECHNICAL_TOKEN)\\s+)+",
    RegexOption.IGNORE_CASE,
)
private val collectionTechnicalSuffixRegex = Regex(
    "(?:\\s+(?:$COLLECTION_TECHNICAL_TOKEN|HEVC|RAW)(?:/(?:RAW|HD|UHD))?)+$",
    RegexOption.IGNORE_CASE,
)
private val collectionAcronyms = setOf("BBC", "HBO", "TV", "UK", "US", "VIP")

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MediaGrid(
    entries: List<MediaEntry>,
    programs: Map<String, List<Program>>,
    columnsMinWidth: Dp,
    resetKey: Any?,
    modifier: Modifier = Modifier,
    header: (LazyGridScope.() -> Unit)? = null,
    footer: (LazyGridScope.() -> Unit)? = null,
    preparedPresentations: Map<String, MediaPresentation> = emptyMap(),
    onEntryClick: (MediaEntry) -> Unit,
    onEntryHiddenChange: ((MediaEntry, Boolean) -> Unit)? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val gridState = rememberLazyGridState(cacheWindow = mediaGridCacheWindow(deviceClass))
    val resetToken = resetKey.toString()
    var handledResetToken by rememberSaveable { mutableStateOf(resetToken) }
    var hiddenChannelMenuId by rememberSaveable(resetToken) { mutableStateOf<String?>(null) }
    RouteModalActiveEffect(hiddenChannelMenuId != null)
    LaunchedEffect(resetToken) {
        if (handledResetToken != resetToken) {
            handledResetToken = resetToken
            gridState.scrollToItem(0)
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(columnsMinWidth),
        state = gridState,
        modifier = modifier.testTag(MediaGridTestTags.Grid),
        contentPadding = mediaGridPadding(deviceClass),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        header?.invoke(this)
        gridItems(entries, key = MediaEntry::id, contentType = { it.type }) { entry ->
            val canHide = entry.isLive && onEntryHiddenChange != null
            val presentation = preparedPresentations[entry.id] ?: entry.mediaPresentation()
            val program = programs[entry.id]?.firstOrNull()
            Box {
                MediaCard(
                    entry = entry,
                    program = program,
                    displayTitle = presentation.displayTitle,
                    displaySubtitle = entry.cardSubtitle(program, presentation),
                    capabilityBadgeLabel = presentation.subtitleCardBadgeLabel(),
                    onClick = { onEntryClick(entry) },
                    onLongClick = if (canHide) ({ hiddenChannelMenuId = entry.id }) else null,
                    badgeLabel = if (entry.userHidden) "HIDDEN" else entry.vipBadgeLabel(),
                    modifier = Modifier
                        .padding(mediaGridItemPadding(deviceClass))
                        .fillMaxWidth()
                        .then(
                            if (canHide) {
                                Modifier.semantics {
                                    customActions = listOf(
                                        hiddenChannelAccessibilityAction(entry) { hidden ->
                                            onEntryHiddenChange(entry, hidden)
                                        },
                                    )
                                }
                            } else {
                                Modifier
                            },
                        ),
                )
                if (canHide && !deviceClass.isTelevision) {
                    IconButton(
                        onClick = { hiddenChannelMenuId = entry.id },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(3.dp),
                    ) {
                        Icon(Icons.Rounded.MoreVert, "Channel options for ${entry.name}")
                    }
                }
                if (canHide) {
                    HiddenChannelActionsMenu(
                        entry = entry,
                        expanded = hiddenChannelMenuId == entry.id,
                        onDismiss = { hiddenChannelMenuId = null },
                        onHiddenChange = { hidden -> onEntryHiddenChange(entry, hidden) },
                        modifier = Modifier.testTag(LibraryScreenTestTags.hiddenChannelMenu(entry.id)),
                    )
                }
            }
        }
        footer?.invoke(this)
    }
}

@Composable
private fun TvDiscoveryChrome(
    entry: MediaEntry?,
    program: Program?,
    emptyTitle: String,
    emptySubtitle: String,
    stateDescription: String,
    controls: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    preparedPresentation: MediaPresentation? = null,
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .semantics { this.stateDescription = stateDescription }
            .testTag(TvDiscoveryTestTags.Chrome),
    ) {
        if (tvDiscoveryUsesSplitHeader(maxWidth)) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 126.dp).padding(horizontal = 4.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.Top,
            ) {
                TvDiscoverySummary(
                    entry = entry,
                    program = program,
                    emptyTitle = emptyTitle,
                    emptySubtitle = emptySubtitle,
                    preparedPresentation = preparedPresentation,
                    modifier = Modifier.weight(.46f),
                )
                Box(Modifier.weight(.54f)) { controls() }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TvDiscoverySummary(
                    entry = entry,
                    program = program,
                    emptyTitle = emptyTitle,
                    emptySubtitle = emptySubtitle,
                    preparedPresentation = preparedPresentation,
                    modifier = Modifier.fillMaxWidth(),
                )
                controls()
            }
        }
    }
}

@Composable
private fun TvDiscoverySummary(
    entry: MediaEntry?,
    program: Program?,
    emptyTitle: String,
    emptySubtitle: String,
    modifier: Modifier = Modifier,
    preparedPresentation: MediaPresentation? = null,
) {
    val presentation = preparedPresentation ?: entry?.mediaPresentation()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            presentation?.displayTitle ?: emptyTitle,
            modifier = Modifier.testTag(TvDiscoveryTestTags.SummaryTitle),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            entry?.cardSubtitle(program, presentation) ?: emptySubtitle,
            modifier = Modifier.testTag(TvDiscoveryTestTags.SummaryMetadata),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        entry?.plot?.trim()?.takeIf(String::isNotBlank)?.let { plot ->
            Text(
                plot,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TvDiscoveryCard(
    entry: MediaEntry,
    program: Program?,
    showTypeLabel: Boolean,
    onFocusChanged: (Boolean) -> Unit,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    journeyFocusKey: String = entry.id,
    preparedPresentation: MediaPresentation? = null,
    displayTitle: String = (preparedPresentation ?: entry.mediaPresentation()).displayTitle,
    metadataOverride: String? = null,
    supportingText: String? = null,
    customActions: List<CustomAccessibilityAction> = emptyList(),
    initialFocusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
    downFocusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    val cardHeight = tvDiscoveryCardHeight(LocalDensity.current.fontScale)
    val resumeLabel = entry.discoveryResumeLabel()
    val resumeFraction = entry.discoveryResumeFraction()
    val metadata = metadataOverride ?: buildList {
        if (showTypeLabel) add(entry.type.displayName())
        entry.cardSubtitle(program, preparedPresentation).takeIf(String::isNotBlank)?.let(::add)
        entry.subtitleCardBadgeLabel()?.let(::add)
    }.distinct().joinToString(" · ")
    val primarySupportingText = supportingText?.takeIf(String::isNotBlank) ?: resumeLabel
    val semanticLabel = buildList {
        add(displayTitle)
        metadata.takeIf(String::isNotBlank)?.let(::add)
        primarySupportingText?.let(::add)
        entry.plot.trim().takeIf { it.isNotBlank() && primarySupportingText == null }?.let(::add)
    }.joinToString(". ")
    FocusSurface(
        onClick = onClick,
        onLongClick = onLongClick,
        onFocusChanged = onFocusChanged,
        modifier = modifier
            .height(cardHeight)
            .then(if (initialFocusRequester != null) Modifier.focusRequester(initialFocusRequester) else Modifier)
            .then(
                if (upFocusRequester != null || downFocusRequester != null) {
                    Modifier.focusProperties {
                        upFocusRequester?.let { up = it }
                        downFocusRequester?.let { down = it }
                    }
                } else {
                    Modifier
                },
            )
            .browseJourneyFocusTarget(journeyFocusKey)
            .semantics(mergeDescendants = true) {
                contentDescription = semanticLabel
                this.customActions = customActions
            },
    ) {
        Row(Modifier.fillMaxSize()) {
            MediaBackdrop(
                entry = entry,
                modifier = Modifier.width(146.dp).fillMaxHeight(),
            )
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    displayTitle,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.mediaCardTitle,
                )
                Text(
                    metadata,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.mediaCardMetadata,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                entry.plot.trim().takeIf { it.isNotBlank() && primarySupportingText == null }?.let { plot ->
                    Text(
                        plot,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                primarySupportingText?.let { label ->
                    Text(
                        label,
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    resumeFraction?.let { fraction ->
                        MediaProgressBar(
                            progress = fraction,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .testTag(TvDiscoveryTestTags.ResumeProgress),
                        )
                    }
                }
                if (entry.isLive && program?.isNow() == true) {
                    Spacer(Modifier.weight(1f))
                    MediaProgressBar(
                        progress = program.progress(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .testTag(TvDiscoveryTestTags.ProgramProgress),
                    )
                }
            }
        }
    }
}

@Composable
internal fun TvInlineRefreshStatus(
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!loading && error == null) return
    val tag = if (error == null) RefreshStatusTestTags.Loading else RefreshStatusTestTags.Error
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .semantics {
                liveRegion = LiveRegionMode.Polite
                if (error != null) this.error(error)
            }
            .testTag(tag),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (error == null) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text("Refreshing…", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        } else {
            Icon(Icons.Rounded.Error, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            Text(error, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onRetry, modifier = Modifier.testTag(RefreshStatusTestTags.Retry)) {
                Text("Retry")
            }
        }
    }
}

@Composable
internal fun TvSearchTypeSelector(
    value: ContentType?,
    availableTypes: List<ContentType>,
    modifier: Modifier = Modifier,
    onSelect: (ContentType?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    RouteModalActiveEffect(expanded)
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = modifier
                .heightIn(min = 48.dp)
                .televisionActionFocusOutline()
                .semantics {
                    contentDescription = "Result type"
                    stateDescription = value?.displayName() ?: "All types"
                }
                .testTag(TvDiscoveryTestTags.TypeFilter),
            shape = RoundedCornerShape(24.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (value != null) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                contentColor = if (value != null) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
            ),
        ) {
            Text(value?.displayName() ?: "All types", style = MaterialTheme.typography.labelLarge.copy(
                fontSize = 16.sp, lineHeight = 20.sp,
            ))
            Icon(Icons.Rounded.ArrowDropDown, null, Modifier.padding(start = 8.dp).size(18.dp))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = MaterialTheme.colorScheme.surface,
            modifier = Modifier.consumeTvModalEscapingKeys(onBack = { expanded = false }),
        ) {
            listOf<ContentType?>(null).plus(availableTypes).forEach { type ->
                val selectedType = type == value
                val rowShape = RoundedCornerShape(8.dp)
                DropdownMenuItem(
                    text = {
                        Text(
                            type?.displayName() ?: "All types",
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 22.sp),
                            color = if (selectedType) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        )
                    },
                    trailingIcon = if (selectedType) {
                        { Icon(Icons.Rounded.CheckCircle, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer) }
                    } else null,
                    onClick = {
                        expanded = false
                        onSelect(type)
                    },
                    modifier = Modifier
                        .heightIn(min = 52.dp)
                        .televisionActionFocusOutline(radius = 8.dp)
                        .clip(rowShape)
                        .background(if (selectedType) MaterialTheme.colorScheme.primaryContainer else Color.Transparent, rowShape)
                        .semantics { selected = selectedType }
                        .testTag(TvDiscoveryTestTags.typeFilterOption(type)),
                )
            }
        }
    }
}

internal object SortSelectorTestTags {
    const val Row = "sort-selector-row"
    fun option(sort: SortMode): String = "sort-option-${sort.name.lowercase()}"
}

@Composable
internal fun SortSelector(
    value: SortMode,
    onSelect: (SortMode) -> Unit,
    compact: Boolean = false,
    focusModifier: Modifier = Modifier,
) {
    val deviceClass = LocalAppDeviceClass.current
    if (deviceClass.isTelevision && !compact) {
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup()
                .testTag(SortSelectorTestTags.Row),
            contentPadding = PaddingValues(vertical = 4.dp, horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            lazyItems(SortMode.entries, key = { it.name }, contentType = { "sort-option" }) { sort ->
                FilterChip(
                    selected = value == sort,
                    onClick = { onSelect(sort) },
                    modifier = focusModifier.testTag(SortSelectorTestTags.option(sort)),
                    label = { Text(sort.label) },
                    leadingIcon = if (value == sort) {
                        { Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp)) }
                    } else {
                        null
                    },
                )
            }
        }
        return
    }
    var expanded by remember { mutableStateOf(false) }
    RouteModalActiveEffect(expanded)
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = focusModifier
                .semantics {
                    contentDescription = "Sort by"
                    stateDescription = value.label
                }
                .testTag(SortSelectorTestTags.Row),
        ) {
            Icon(Icons.AutoMirrored.Rounded.Sort, null, Modifier.size(18.dp))
            Text(value.label, Modifier.padding(start = 8.dp))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.consumeTvModalEscapingKeys(onBack = { expanded = false }),
        ) {
            SortMode.entries.forEach { sort ->
                AppMenuItem(
                    text = { Text(sort.label) },
                    onClick = { expanded = false; onSelect(sort) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GuideScreen(
    state: GuideState,
    viewModel: AppViewModel,
    onRecordIntent: () -> Unit = {},
) {
    val deviceClass = LocalAppDeviceClass.current
    val television = deviceClass.isTelevision
    val guideNow = rememberProgrammeGuideNow()
    val listState = rememberLazyListState(cacheWindow = guideChannelCacheWindow(deviceClass))
    val firstChannelFocusRequester = remember { FocusRequester() }
    // Up from the first row returns to the time bar's last used control.
    val timeBarFocusRequester = remember { FocusRequester() }
    val contentFocusSignal = LocalContentFocusSignal.current
    var handledContentFocusSignal by remember { mutableIntStateOf(contentFocusSignal) }
    val journeyState = LocalBrowseJourneyState.current
    val journeyKey = LocalBrowseJourneyRouteKey.current
    // Read only by the details panel, so moving focus never recomposes the rows.
    val focusedProgramme = remember { mutableStateOf<GuideFocus?>(null) }
    val onProgramFocused = remember(focusedProgramme) {
        { channel: MediaEntry, program: Program? -> focusedProgramme.value = GuideFocus(channel, program) }
    }
    var pendingRecording by remember { mutableStateOf<GuideFocus?>(null) }
    val onRecordRequest = remember { { channel: MediaEntry, program: Program -> pendingRecording = GuideFocus(channel, program) } }
    // One schedule per row, keyed by start time. A row whose schedule did not change keeps its
    // list, so one row loading a week of listings neither redoes nor recomposes the others.
    val rowMemo = remember { GuideRowMemo { _, programs -> guideRowPrograms(programs) } }
    val rowPrograms = remember(state.programs) { rowMemo.of(state.programs) }
    val windowEndAt = state.windowStartAt + state.windowHours * 3_600_000L
    // TV rows share one start time and keep to one anchor time. Left and Right move both; Earlier,
    // Now, Later and a day start them again; Up and Down keep the anchor. The view lives in the
    // guide's state, so the rows come back at the time they showed after Back from the player.
    val gridOrigin = remember(state.viewMoves) {
        mutableLongStateOf(state.viewStartAt ?: guideGridInitialOrigin(state.windowStartAt, state.windowHours, System.currentTimeMillis()))
    }
    // Read only when a key moves focus, so a new anchor never recomposes the rows.
    val gridAnchor = remember(state.viewMoves) {
        mutableLongStateOf(state.viewAnchorAt ?: guideGridInitialAnchor(state.windowStartAt, state.windowHours, System.currentTimeMillis()))
    }
    val onGridMove = remember(gridOrigin, gridAnchor) {
        { origin: Long, anchor: Long ->
            gridOrigin.longValue = origin
            gridAnchor.longValue = anchor
        }
    }
    // Key handlers made once read the current channels and schedules through these.
    val latestChannels by rememberUpdatedState(state.channels)
    val latestRows by rememberUpdatedState(rowPrograms)
    // Opening the guide focuses what is on now in the first channel, also across the refresh that
    // follows, until the viewer moves. Back from the player restores its programme instead.
    var wantsOpeningFocus by remember { mutableStateOf(television) }
    var placedOpeningTarget by remember { mutableStateOf<String?>(null) }
    val firstChannel = state.channels.firstOrNull()
    val openingTarget = if (wantsOpeningFocus && !state.loading && state.channelLoadCompleted && firstChannel != null) {
        // An hour is the least the rows ever show; a programme beyond it waits for the channel instead.
        guideRowProgramInView(
            guideShownPrograms(rowPrograms[firstChannel.id].orEmpty()), guideNow, gridOrigin.longValue, 3_600_000L,
            state.windowStartAt, windowEndAt,
        )?.let { guideProgramFocusKey(firstChannel.id, it.program) }
            ?: GuideScreenTestTags.channelAction(firstChannel.id).takeIf {
                firstChannel.id in state.loadedProgramChannelIds || firstChannel.id in state.programLoadErrors
            }
    } else {
        null
    }
    LaunchedEffect(openingTarget) {
        val target = openingTarget ?: return@LaunchedEffect
        // Back's restore is requested as the route returns; let it arrive first.
        withFrameNanos { }
        withFrameNanos { }
        if (journeyKey == null || journeyState == null) {
            listState.scrollToItem(0)
            repeat(12) {
                withFrameNanos { }
                if (runCatching { firstChannelFocusRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
            }
            return@LaunchedEffect
        }
        val pending = journeyState.pendingFocusRestore(journeyKey)
        val focusedElsewhere = journeyState.hasActiveFocus(journeyKey) &&
            journeyState.rememberedFocusTarget(journeyKey) != placedOpeningTarget
        if ((pending != null && pending != placedOpeningTarget) || focusedElsewhere) {
            wantsOpeningFocus = false
            return@LaunchedEffect
        }
        listState.scrollToItem(0)
        placedOpeningTarget = target
        journeyState.fallbackFocusRestore(journeyKey, target)
    }
    LaunchedEffect(contentFocusSignal, state.channels.firstOrNull()?.id) {
        if (!television || contentFocusSignal <= 0 || contentFocusSignal == handledContentFocusSignal || state.channels.isEmpty()) {
            return@LaunchedEffect
        }
        journeyKey?.let { journeyState?.cancelFocusRestore(it) }
        // A retained guide can leave its first channel outside the Lazy viewport. Compose it
        // before requesting entry; its local signal listener cannot receive a request while detached.
        listState.scrollToItem(0)
        repeat(12) {
            withFrameNanos { }
            if (runCatching { firstChannelFocusRequester.requestFocus() }.getOrDefault(false)) {
                handledContentFocusSignal = contentFocusSignal
                return@LaunchedEffect
            }
        }
    }
    val pendingFocusKey = journeyKey?.let { journeyState?.pendingFocusRestore(it) }
    val retainedFocusKey = pendingFocusKey ?: journeyKey?.let { journeyState?.rememberedFocusTarget(it) }
    val retainedChannel = state.channels.firstOrNull { channel ->
        retainedFocusKey == GuideScreenTestTags.channelAction(channel.id) ||
            retainedFocusKey?.startsWith(guideProgramFocusPrefix(channel.id)) == true
    }
    val waitingForRetainedSchedule = retainedChannel != null &&
        retainedFocusKey?.startsWith(guideProgramFocusPrefix(retainedChannel.id)) == true &&
        retainedChannel.id !in state.loadedProgramChannelIds &&
        retainedChannel.id !in state.programLoadErrors
    val retainedTargetWasActive = journeyKey?.let { journeyState?.hasActiveFocus(it) } == true
    LaunchedEffect(waitingForRetainedSchedule, retainedFocusKey) {
        if (waitingForRetainedSchedule && retainedTargetWasActive && journeyKey != null) {
            // A stale route refresh can clear the schedule after Back has already restored
            // its programme. Retain that target before its focus node detaches.
            // Detaching the programme may already have moved native focus to another channel
            // before this effect runs. Restore the captured programme, not that incidental target.
            journeyState?.fallbackFocusRestore(journeyKey, retainedFocusKey)
        }
    }
    // A week of listings per row: each row's keys are made once per schedule, not per refresh.
    val shelfKeyMemo = remember { GuideRowMemo { channelId, programs -> programs.map { guideProgramFocusKey(channelId, it) } } }
    val focusShelves = remember(state.channels, rowPrograms, state.error) {
        val programKeys = shelfKeyMemo.of(rowPrograms)
        buildList {
            add(BrowseFocusShelf(
                "guide-time",
                listOfNotNull(
                    GuideScreenTestTags.DayPicker.takeIf { television },
                    GuideScreenTestTags.Earlier,
                    GuideScreenTestTags.Now,
                    GuideScreenTestTags.Later,
                ),
            ))
            state.channels.forEach { channel ->
                add(BrowseFocusShelf(
                    key = GuideScreenTestTags.channelRow(channel.id),
                    itemKeys = listOf(GuideScreenTestTags.channelAction(channel.id)) + programKeys[channel.id].orEmpty(),
                ))
            }
            if (state.error != null && state.channels.isEmpty()) {
                add(BrowseFocusShelf("guide-error", listOf(GuideScreenTestTags.Retry)))
            }
        }
    }
    ReconcileBrowseFocusShelvesEffect(focusShelves, resolveMissingTarget = !state.loading && !waitingForRetainedSchedule)
    LaunchedEffect(pendingFocusKey, state.channels) {
        if (pendingFocusKey == null) return@LaunchedEffect
        val index = state.channels.indexOfFirst { channel ->
            pendingFocusKey == GuideScreenTestTags.channelAction(channel.id) ||
                pendingFocusKey.startsWith(guideProgramFocusPrefix(channel.id))
        }
        if (index >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == index }) {
            listState.scrollToItem(index)
        }
    }
    // Only shown beside listed channels; without any, the failure fills the screen with its Retry.
    val scheduleError = (state.error ?: state.programLoadErrors.values.firstOrNull())
        ?.takeIf { state.channels.isNotEmpty() }
        ?.let { "Programme schedule unavailable · $it" }
    // The guide is drawn under the TV top bar like the browse screens; start below it.
    Column(Modifier.fillMaxSize().padding(top = LocalTvShellContentTopInset.current).onPreviewKeyEvent { event ->
        val nativeEvent = event.nativeKeyEvent
        // The viewer has taken over; the opening focus no longer follows refreshes.
        if (nativeEvent.action == NativeKeyEvent.ACTION_DOWN) wantsOpeningFocus = false
        if (television && journeyKey != null &&
            nativeEvent.action == NativeKeyEvent.ACTION_DOWN &&
            nativeEvent.keyCode in listOf(
                NativeKeyEvent.KEYCODE_DPAD_LEFT, NativeKeyEvent.KEYCODE_DPAD_RIGHT,
                NativeKeyEvent.KEYCODE_DPAD_UP, NativeKeyEvent.KEYCODE_DPAD_DOWN,
            )
        ) {
            journeyState?.cancelFocusRestore(journeyKey)
        }
        false
    }) {
        if (television) {
            // The panel keeps its height whatever it shows, and a refresh is a small note in its
            // corner, so nothing pushes the rows down.
            GuideTvFocusPanel(
                focus = { guideFocusShown(focusedProgramme.value, state.channels, rowPrograms) },
                programsOf = { channelId -> rowPrograms[channelId].orEmpty() },
                now = guideNow,
                loading = state.loading && state.channels.isNotEmpty(),
                error = scheduleError,
                onRetry = viewModel::retryGuide,
                modifier = Modifier.padding(start = TvScreenGutter, end = TvScreenGutter, top = 4.dp),
                collectionLabel = state.collectionLabel,
            )
        } else {
            GuideHeader(
                viewAt = state.viewAnchorAt ?: guideNow,
                now = guideNow,
                collectionLabel = state.collectionLabel,
                // Phones and tablets have no time line: their strips open two hours away.
                onEarlier = {
                    val at = state.viewAnchorAt ?: System.currentTimeMillis()
                    val view = guidePagedView(GuideView(at, at), GUIDE_STRIP_PAGE_MS, -1, state.windowStartAt, windowEndAt)
                    viewModel.showGuideAt(view.startAt, view.startAt)
                },
                onNow = viewModel::jumpGuideToNow,
                onLater = {
                    val at = state.viewAnchorAt ?: System.currentTimeMillis()
                    val view = guidePagedView(GuideView(at, at), GUIDE_STRIP_PAGE_MS, 1, state.windowStartAt, windowEndAt)
                    viewModel.showGuideAt(view.startAt, view.startAt)
                },
            )
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val stripWidth = (maxWidth - guideRowHorizontalPadding(deviceClass) * 2 - GuideTvChannelWidth - GuideTvStripGap)
                .coerceAtLeast(GuideGridDpPerMinute * 60)
            val spanMs = (stripWidth / GuideGridDpPerMinute * 60_000f).toLong()
            val origin = gridOrigin.longValue.coerceIn(state.windowStartAt, maxOf(state.windowStartAt, windowEndAt - spanMs))
            // Focus arriving in row [index] at [anchor] (Up, Down, Now) lands on its programme then,
            // or on its channel when it lists nothing in view; the rows move only as far as that needs.
            val focusRowAt: (index: Int, anchor: Long, from: Long) -> Boolean = { index, anchor, from ->
                val target = latestChannels.getOrNull(index)
                if (target == null || journeyKey == null || journeyState == null) {
                    false
                } else {
                    val found = guideRowProgramInView(
                        guideShownPrograms(latestRows[target.id].orEmpty()), anchor, from, spanMs,
                        state.windowStartAt, windowEndAt,
                    )
                    if (found != null) gridOrigin.longValue = found.originAt
                    journeyState.fallbackFocusRestore(
                        journeyKey,
                        found?.let { guideProgramFocusKey(target.id, it.program) } ?: GuideScreenTestTags.channelAction(target.id),
                    )
                    true
                }
            }
            // Made again only when the rows move, so a schedule loading or focus moving recomposes
            // no row but the one it concerns.
            val grid = if (television) {
                remember(origin, spanMs, state.windowStartAt, windowEndAt, onGridMove) {
                    GuideGrid(
                        originAt = origin,
                        spanMs = spanMs,
                        windowStartAt = state.windowStartAt,
                        windowEndAt = windowEndAt,
                        onMove = onGridMove,
                        onVerticalMove = { channelId, step ->
                            val index = latestChannels.indexOfFirst { it.id == channelId } + step
                            if (index < 0) {
                                runCatching { timeBarFocusRequester.requestFocus() }.getOrDefault(false)
                            } else {
                                // Up and Down land on the programme covering the anchor time in the next row.
                                focusRowAt(index, gridAnchor.longValue, origin)
                            }
                        },
                        onOpen = { viewModel.keepGuideView(origin, gridAnchor.longValue) },
                    )
                }
            } else {
                null
            }
            val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            Column(Modifier.fillMaxSize()) {
                if (television) {
                    GuideTimeBar(
                        originAt = origin,
                        spanMs = spanMs,
                        now = guideNow,
                        // The day most of the rows show names the bar, so it turns over with them at midnight.
                        shownDay = scheduleDayStart(origin + spanMs / 2),
                        days = { guidePickerDays(state.channels, System.currentTimeMillis()) },
                        onEarlier = {
                            val view = guidePagedView(GuideView(origin, gridAnchor.longValue), spanMs, -1, state.windowStartAt, windowEndAt)
                            viewModel.showGuideAt(view.startAt, view.anchorAt)
                        },
                        onNow = {
                            viewModel.jumpGuideToNow()
                            // Like opening the guide: focus lands on what is on now in the first channel.
                            val now = System.currentTimeMillis()
                            focusRowAt(0, now, guideGridInitialOrigin(state.windowStartAt, state.windowHours, now))
                        },
                        onLater = {
                            val view = guidePagedView(GuideView(origin, gridAnchor.longValue), spanMs, 1, state.windowStartAt, windowEndAt)
                            viewModel.showGuideAt(view.startAt, view.anchorAt)
                        },
                        onDay = { day ->
                            val view = guideDayView(gridAnchor.longValue, day).within(spanMs, state.windowStartAt, windowEndAt)
                            viewModel.showGuideAt(view.startAt, view.anchorAt)
                        },
                        onDown = { focusRowAt(0, gridAnchor.longValue, origin) },
                        entryRequester = timeBarFocusRequester,
                    )
                }
                when {
                    state.error != null && state.channels.isEmpty() -> {
                        ContentFocusEmptyState("Guide failed", state.error, Modifier.fillMaxSize()) { focusModifier ->
                            FilledTonalButton(
                                onClick = viewModel::retryGuide,
                                modifier = focusModifier.browseJourneyFocusTarget(GuideScreenTestTags.Retry).testTag(GuideScreenTestTags.Retry),
                            ) {
                                Text("Retry")
                            }
                        }
                    }
                    state.loading && state.channels.isEmpty() -> ContentFocusLoadingPane("Loading programme guide")
                    state.channels.isEmpty() -> {
                        val emptyMessage = state.collectionLabel?.takeIf { state.guideOnly }
                            ?.let { "No $it channels list programmes. Choose another country in Live TV." }
                            ?: "Synchronize a provider with XMLTV or EPG support."
                        ContentFocusEmptyState("No guide data", emptyMessage, Modifier.fillMaxSize())
                    }
                    else -> {
                        if (!television && (state.loading || scheduleError != null)) {
                            InlineRefreshStatus(
                                loading = state.loading,
                                error = scheduleError,
                                onRetry = viewModel::retryGuide,
                                modifier = Modifier.padding(horizontal = utilityScreenHorizontalPadding(deviceClass)),
                            )
                        }
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .onFocusChanged { if (!it.hasFocus) focusedProgramme.value = null }
                                .focusGroup(),
                            contentPadding = guideListPadding(deviceClass),
                            verticalArrangement = Arrangement.spacedBy(if (television) GuideTvRowSpacing else 8.dp),
                        ) {
                            lazyItemsIndexed(state.channels, key = { _, channel -> channel.id }, contentType = { _, _ -> "guide-channel" }) { index, channel ->
                                LaunchedEffect(channel.id, state.windowStartAt, state.windowHours, state.loading, state.programRetryGeneration) {
                                    if (!state.loading) viewModel.ensureGuidePrograms(channel)
                                }
                                GuideChannelRow(
                                    channel = channel,
                                    programs = rowPrograms[channel.id].orEmpty(),
                                    programsLoaded = channel.id in state.loadedProgramChannelIds,
                                    programLoadError = state.programLoadErrors[channel.id],
                                    viewModel = viewModel,
                                    now = guideNow,
                                    onRetryPrograms = {},
                                    onRecordIntent = onRecordIntent,
                                    focusOnContentRequest = index == 0,
                                    contentFocusRequester = firstChannelFocusRequester.takeIf { index == 0 },
                                    onProgramFocused = onProgramFocused,
                                    onRecordRequest = onRecordRequest,
                                    grid = grid,
                                    // TV rows follow the grid; the view's moves would only recompose them.
                                    stripViewAt = state.viewAnchorAt.takeUnless { television },
                                    stripViewMoves = if (television) 0 else state.viewMoves,
                                )
                            }
                        }
                    }
                }
            }
            if (television && state.channels.isNotEmpty()) {
                GuideNowLine(
                    originAt = origin,
                    spanMs = spanMs,
                    now = guideNow,
                    stripStartX = guideRowHorizontalPadding(deviceClass) + GuideTvChannelWidth + GuideTvStripGap,
                    topY = GuideTvTimeBarHeight * fontScale - 6.dp,
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
    }
    pendingRecording?.let { request ->
        GuideRecordDialog(
            request = request,
            onRecord = {
                pendingRecording = null
                val program = request.program ?: return@GuideRecordDialog
                runRecordingAction(onRecordIntent) { viewModel.recordProgram(request.channel, program) }
            },
            onDismiss = { pendingRecording = null },
        )
    }
}

/** The focused programme, or a focused channel (no programme) and what is on it now. */
internal data class GuideFocus(val channel: MediaEntry, val program: Program?)

/** TV programme width per minute of airtime; two hours fill the rows beside the channels. */
internal val GuideGridDpPerMinute = 6.dp
internal val GuideTvChannelWidth = 200.dp

/** How far Earlier and Later move a phone's or tablet's strips, which have no time line. */
internal const val GUIDE_STRIP_PAGE_MS = 2 * 3_600_000L

/** The time every TV row starts at and how much of it the rows show. */
internal data class GuideGrid(
    val originAt: Long,
    val spanMs: Long,
    val windowStartAt: Long,
    val windowEndAt: Long,
    val onMove: (origin: Long, anchor: Long) -> Unit,
    /** Moves focus to the programme covering the anchor [step] rows away; false when there is none. */
    val onVerticalMove: (channelId: String, step: Int) -> Boolean,
    /** Keeps the rows' time as a programme or channel opens, so Back finds them where they were. */
    val onOpen: () -> Unit = {},
)

/** OK on a programme still to come asks before recording it. */
@Composable
private fun GuideRecordDialog(request: GuideFocus, onRecord: () -> Unit, onDismiss: () -> Unit) {
    val program = request.program ?: return
    val recordFocusRequester = remember { FocusRequester() }
    LaunchedEffect(program.id) {
        withFrameNanos { }
        runCatching { recordFocusRequester.requestFocus() }
    }
    val channelName = remember(request.channel) { request.channel.mediaPresentation().displayTitle }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.consumeTvModalEscapingKeys(onBack = onDismiss).testTag(GuideScreenTestTags.RecordDialog),
        title = { Text(program.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = { Text("$channelName · ${formatDateTime(program.startAt)}–${formatTime(program.endAt)}") },
        confirmButton = {
            FilledTonalButton(
                onClick = onRecord,
                modifier = Modifier.focusRequester(recordFocusRequester).testTag(GuideScreenTestTags.RecordConfirm),
            ) { Text("Record") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(GuideScreenTestTags.RecordCancel)) { Text("Cancel") }
        },
    )
}

// The channel length keeps programme keys unambiguous even when provider IDs contain separators.
private fun guideProgramFocusPrefix(channelId: String): String = "guide-program:${channelId.length}:$channelId:"

// Keyed by start time: the same programme keeps its key when a refresh brings it under another id.
private fun guideProgramFocusKey(channelId: String, program: Program): String =
    guideProgramFocusPrefix(channelId) + program.startAt

@Composable
internal fun rememberProgrammeGuideNow(
    nowMillis: () -> Long = System::currentTimeMillis,
    tickMillis: Long = 30_000L,
): Long {
    var now by remember(nowMillis) { mutableLongStateOf(nowMillis()) }
    LaunchedEffect(nowMillis, tickMillis) {
        while (true) {
            delay(tickMillis)
            now = nowMillis()
        }
    }
    return now
}

/** Phones and tablets: the title, the time the strips show and Earlier, Now and Later. */
@Composable
internal fun GuideHeader(
    /** The time the strips open on: the day and time the subtitle names. */
    viewAt: Long,
    onEarlier: () -> Unit,
    onNow: () -> Unit,
    onLater: () -> Unit,
    /** The Live TV country the guide lists, named so the scope is never a surprise. */
    collectionLabel: String? = null,
    now: Long = System.currentTimeMillis(),
) {
    // SectionTitle fills its parent's width. Keeping controls in its action slot prevents
    // the title from measuring them off screen, while phones need a separate control row.
    val compact = LocalAppDeviceClass.current == AppDeviceClass.Phone || LocalDensity.current.fontScale >= 1.5f
    val controls: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onEarlier, modifier = Modifier.televisionActionFocusOutline()
                .browseJourneyFocusTarget(GuideScreenTestTags.Earlier).testTag(GuideScreenTestTags.Earlier)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Earlier")
            }
            FilledTonalButton(onClick = onNow, modifier = Modifier.televisionActionFocusOutline()
                .browseJourneyFocusTarget(GuideScreenTestTags.Now).testTag(GuideScreenTestTags.Now)) { Text("Now") }
            IconButton(onClick = onLater, modifier = Modifier.televisionActionFocusOutline()
                .browseJourneyFocusTarget(GuideScreenTestTags.Later).testTag(GuideScreenTestTags.Later)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, "Later")
            }
        }
    }
    Column(Modifier.fillMaxWidth().testTag(GuideScreenTestTags.Header)) {
        SectionTitle(
            title = "TV guide",
            subtitle = listOfNotNull(collectionLabel, "${scheduleDayLabel(viewAt, now)} · ${formatTime(viewAt)}").joinToString(" · "),
            action = controls.takeUnless { compact },
        )
        if (compact) {
            Box(
                Modifier.fillMaxWidth().padding(horizontal = utilityScreenHorizontalPadding(LocalAppDeviceClass.current)),
                contentAlignment = Alignment.CenterEnd,
            ) { controls() }
        }
    }
}

@Composable
internal fun GuideChannelRow(
    channel: MediaEntry,
    programs: List<Program>,
    programsLoaded: Boolean,
    programLoadError: String?,
    viewModel: AppViewModel,
    now: Long,
    onRetryPrograms: () -> Unit,
    onRecordIntent: () -> Unit = {},
    focusOnContentRequest: Boolean = false,
    contentFocusRequester: FocusRequester? = null,
    onProgramFocused: (MediaEntry, Program?) -> Unit = { _, _ -> },
    /** Asks before recording a programme still to come; without it OK records at once. */
    onRecordRequest: ((MediaEntry, Program) -> Unit)? = null,
    /** On TV, lays programmes out on the shared time line instead of a strip of their own. */
    grid: GuideGrid? = null,
    /** Without a time line: the time the strip opens on (null is now), and a count of moves to it. */
    stripViewAt: Long? = null,
    stripViewMoves: Int = 0,
) {
    val deviceClass = LocalAppDeviceClass.current
    val phone = deviceClass == AppDeviceClass.Phone
    val displayName = remember(channel) { channel.mediaPresentation().displayTitle }
    val rowModifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = guideRowHorizontalPadding(deviceClass))
        .focusGroup()
        .testTag(GuideScreenTestTags.channelRow(channel.id))
    // The strip registers each programme's requester; Right from the channel uses them.
    val requesters = remember(channel.id) { HashMap<Long, FocusRequester>() }
    if (grid != null) {
        // A compact TV row: five channels show at a glance, and programme cells fill its height.
        Row(
            rowModifier.height(GuideTvRowHeight * LocalDensity.current.fontScale.coerceAtLeast(1f)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GuideTvChannelCell(
                channel = channel,
                displayName = displayName,
                onClick = {
                    grid.onOpen()
                    viewModel.requestPlay(channel.id)
                },
                onLongClick = {
                    grid.onOpen()
                    viewModel.openDetails(channel.id)
                },
                onFocused = { onProgramFocused(channel, null) },
                modifier = Modifier
                    .width(GuideTvChannelWidth)
                    .fillMaxHeight()
                    .contentFocusTarget(focusOnContentRequest, targetRequester = contentFocusRequester)
                    .browseJourneyFocusTarget(GuideScreenTestTags.channelAction(channel.id))
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown || event.key != Key.DirectionRight) return@onPreviewKeyEvent false
                        // Right enters the row at its first programme in view. With nothing listed
                        // there focus stays, never landing on a programme out of sight.
                        val first = guideShownPrograms(programs).firstOrNull {
                            it.endAt > grid.originAt && it.startAt < grid.originAt + grid.spanMs
                        } ?: return@onPreviewKeyEvent true
                        grid.onMove(grid.originAt, guideGridAnchorAfterMove(first, grid.originAt))
                        runCatching { requesters[first.startAt]?.requestFocus() ?: false }.getOrDefault(false)
                    }
                    .testTag(GuideScreenTestTags.channelAction(channel.id)),
            )
            GuideProgramContent(
                channel = channel,
                programs = programs,
                programsLoaded = programsLoaded,
                programLoadError = programLoadError,
                viewModel = viewModel,
                now = now,
                onRetryPrograms = onRetryPrograms,
                onRecordIntent = onRecordIntent,
                onProgramFocused = onProgramFocused,
                onRecordRequest = onRecordRequest,
                grid = grid,
                requesters = requesters,
                modifier = Modifier.padding(start = GuideTvStripGap).weight(1f).fillMaxHeight(),
            )
        }
        return
    }
    val channelContent: @Composable (Modifier) -> Unit = { modifier ->
        FocusSurface(
            onClick = { viewModel.requestPlay(channel.id) },
            onFocusChanged = { focused -> if (focused) onProgramFocused(channel, null) },
            modifier = modifier
                .contentFocusTarget(focusOnContentRequest, targetRequester = contentFocusRequester)
                .browseJourneyFocusTarget(GuideScreenTestTags.channelAction(channel.id))
                .testTag(GuideScreenTestTags.channelAction(channel.id)),
        ) {
            Row(
                (if (phone) Modifier.fillMaxWidth() else Modifier.fillMaxSize()).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChannelLogo(channel, Modifier.size(if (phone) 44.dp else 52.dp))
                Column(Modifier.padding(start = 10.dp)) {
                    channel.channelNumber?.let { Text(it.toString(), style = MaterialTheme.typography.labelSmall) }
                    Text(displayName, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
    if (phone) {
        Column(rowModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            channelContent(Modifier.fillMaxWidth().heightIn(min = 72.dp))
            GuideProgramContent(
                channel = channel,
                programs = programs,
                programsLoaded = programsLoaded,
                programLoadError = programLoadError,
                viewModel = viewModel,
                now = now,
                onRetryPrograms = onRetryPrograms,
                onRecordIntent = onRecordIntent,
                onProgramFocused = onProgramFocused,
                onRecordRequest = onRecordRequest,
                grid = null,
                requesters = requesters,
                stripViewAt = stripViewAt,
                stripViewMoves = stripViewMoves,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        val rowHeight = (if (deviceClass.isTelevision) 82.dp else 94.dp) * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val channelWidth = if (deviceClass.isTelevision) GuideTvChannelWidth else 190.dp
        Row(rowModifier.heightIn(min = rowHeight), verticalAlignment = Alignment.CenterVertically) {
            channelContent(Modifier.width(channelWidth).heightIn(min = rowHeight - 10.dp))
            GuideProgramContent(
                channel = channel,
                programs = programs,
                programsLoaded = programsLoaded,
                programLoadError = programLoadError,
                viewModel = viewModel,
                now = now,
                onRetryPrograms = onRetryPrograms,
                onRecordIntent = onRecordIntent,
                onProgramFocused = onProgramFocused,
                onRecordRequest = onRecordRequest,
                grid = null,
                requesters = requesters,
                stripViewAt = stripViewAt,
                stripViewMoves = stripViewMoves,
                modifier = Modifier.padding(start = 10.dp).weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GuideProgramContent(
    channel: MediaEntry,
    programs: List<Program>,
    programsLoaded: Boolean,
    programLoadError: String?,
    viewModel: AppViewModel,
    now: Long,
    onRetryPrograms: () -> Unit,
    onRecordIntent: () -> Unit,
    onProgramFocused: (MediaEntry, Program?) -> Unit,
    onRecordRequest: ((MediaEntry, Program) -> Unit)?,
    grid: GuideGrid?,
    requesters: HashMap<Long, FocusRequester>,
    modifier: Modifier,
    stripViewAt: Long? = null,
    stripViewMoves: Int = 0,
) {
    val deviceClass = LocalAppDeviceClass.current
    val phone = deviceClass == AppDeviceClass.Phone
    if (grid != null) {
        val noteModifier = modifier.testTag(GuideScreenTestTags.programStrip(channel.id))
        // Quiet and never a focus stop: the row's channel stays the way into it.
        when {
            programs.isNotEmpty() -> GuideGridStrip(
                channel = channel,
                programs = programs,
                grid = grid,
                viewModel = viewModel,
                now = now,
                onRecordIntent = onRecordIntent,
                onProgramFocused = onProgramFocused,
                onRecordRequest = onRecordRequest,
                requesters = requesters,
                modifier = noteModifier,
            )
            // Now/next from the bulk read shows while the row's own schedule loads or after it failed.
            programLoadError != null -> GuideTvRowNote("Schedule unavailable", noteModifier)
            !programsLoaded -> GuideTvRowNote("Loading listings", noteModifier, loading = true)
            else -> GuideTvRowNote("No listings", noteModifier)
        }
        return
    }
    val programListState = rememberLazyListState(cacheWindow = guideProgramCacheWindow(deviceClass))
    val programFocusKeys = remember(channel.id, programs) { programs.map { guideProgramFocusKey(channel.id, it) } }
    RestoreBrowseShelfFocusEffect(programListState, programFocusKeys)
    // Rows open on what is on at the guide's time (now unless Earlier or Later moved it). A row
    // holding focus, or about to get it back, keeps its place.
    val journeyState = LocalBrowseJourneyState.current
    val journeyKey = LocalBrowseJourneyRouteKey.current
    var stripFocused by remember { mutableStateOf(false) }
    LaunchedEffect(channel.id, programs, stripViewAt, stripViewMoves) {
        if (programs.isEmpty() || stripFocused) return@LaunchedEffect
        val restoring = journeyKey?.let { journeyState?.pendingFocusRestore(it) }
            ?.startsWith(guideProgramFocusPrefix(channel.id)) == true
        if (restoring) return@LaunchedEffect
        val index = guideAnchorIndex(programs, stripViewAt ?: System.currentTimeMillis())
        if (programListState.firstVisibleItemIndex != index) programListState.scrollToItem(index)
    }
    val stripModifier = modifier.testTag(GuideScreenTestTags.programStrip(channel.id))
    val statusModifier = stripModifier.heightIn(min = if (phone) 84.dp else 84.dp * LocalDensity.current.fontScale.coerceAtLeast(1f))
    when {
        // Now/next from the bulk read shows while the row's own schedule loads or after it failed.
        programs.isEmpty() && programLoadError != null -> Box(statusModifier, contentAlignment = Alignment.CenterStart) {
            Text(
                "Schedule unavailable",
                Modifier.padding(horizontal = 12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        programs.isEmpty() && !programsLoaded -> OutlinedCard(statusModifier) {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Text("Loading programme information", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        programs.isEmpty() -> OutlinedCard(statusModifier) {
            Text(
                "Programme information unavailable",
                Modifier.fillMaxWidth().padding(16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        else -> {
            val strip: @Composable (Modifier, Dp) -> Unit = { rowModifier, cardWidth ->
                LazyRow(
                    state = programListState,
                    modifier = rowModifier.onFocusChanged { stripFocused = it.hasFocus }.focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = guideProgramStripPadding(deviceClass),
                ) {
                    lazyItems(programs, key = Program::startAt, contentType = { "guide-program" }) { program ->
                        ProgramCard(channel, program, viewModel, now, onRecordIntent, cardWidth, onProgramFocused, onRecordRequest)
                    }
                }
            }
            if (phone) {
                BoxWithConstraints(stripModifier) {
                    strip(Modifier.fillMaxWidth(), minOf(230.dp, (maxWidth - 4.dp).coerceAtLeast(1.dp)))
                }
            } else {
                strip(stripModifier, if (deviceClass.isTelevision) 280.dp else 230.dp)
            }
        }
    }
}

/**
 * One TV row on the shared time line: each programme starts where its time does, so the rows
 * line up, and overlapping listings are drawn side by side rather than on top of each other.
 * Left and Right step to the neighbouring programme, across midnight and the whole week the guide
 * holds, and move the shared start with them; Up and Down then land on the programme at the same
 * time on the next channel.
 */
@Composable
private fun GuideGridStrip(
    channel: MediaEntry,
    programs: List<Program>,
    grid: GuideGrid,
    viewModel: AppViewModel,
    now: Long,
    onRecordIntent: () -> Unit,
    onProgramFocused: (MediaEntry, Program?) -> Unit,
    onRecordRequest: ((MediaEntry, Program) -> Unit)?,
    requesters: HashMap<Long, FocusRequester>,
    modifier: Modifier,
) {
    // Drawn and stepped through without overlaps; entry i is still the row's programme i.
    val shown = remember(programs) { guideShownPrograms(programs) }
    val placements = remember(shown, grid.originAt, grid.spanMs, grid.windowStartAt, grid.windowEndAt) {
        guideGridPlacements(shown, grid.originAt, grid.spanMs, grid.windowStartAt, grid.windowEndAt)
    }
    var pendingFocusStart by remember(channel.id) { mutableStateOf<Long?>(null) }
    LaunchedEffect(pendingFocusStart, placements) {
        val startAt = pendingFocusStart ?: return@LaunchedEffect
        if (placements.none { it.program.startAt == startAt }) return@LaunchedEffect
        withFrameNanos { }
        runCatching { requesters[startAt]?.requestFocus() }
        pendingFocusStart = null
    }
    // Back into a programme of this row first brings its time into view.
    val journeyState = LocalBrowseJourneyState.current
    val journeyKey = LocalBrowseJourneyRouteKey.current
    val pendingRestore = journeyKey?.let { journeyState?.pendingFocusRestore(it) }
    LaunchedEffect(pendingRestore, shown) {
        val target = shown.firstOrNull { guideProgramFocusKey(channel.id, it) == pendingRestore } ?: return@LaunchedEffect
        if (target.endAt > grid.originAt && target.startAt < grid.originAt + grid.spanMs) return@LaunchedEffect
        val origin = guideGridOriginShowing(target, grid.originAt, grid.spanMs, grid.windowStartAt, grid.windowEndAt)
        grid.onMove(origin, guideGridAnchorAfterMove(target, origin))
    }
    // One measurer for the row: each cell shows its time only when all of it fits.
    val timeStyle = MaterialTheme.typography.labelMedium
    val timeMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    Box(modifier.fillMaxWidth().clipToBounds().focusGroup()) {
        if (!guideRowShowsAny(shown, grid.originAt, grid.spanMs)) {
            GuideTvRowNote("No listings for this time", Modifier.fillMaxHeight())
        }
        placements.forEach { placement ->
            // The row's own programme: OK, catch-up and the details panel use its real times.
            val program = programs.getOrElse(placement.index) { placement.program }
            key(program.startAt) {
                val width = (GuideGridDpPerMinute * (placement.durationMs / 60_000f) - GuideTvCellGap).coerceAtLeast(4.dp)
                val timeText = "${formatTime(program.startAt)}–${formatTime(program.endAt)}"
                val timeWidth = remember(timeText, timeStyle, density) {
                    with(density) { timeMeasurer.measure(timeText, timeStyle, softWrap = false, maxLines = 1).size.width.toDp() }
                }
                val availability = channel.programmeAvailability(program, now)
                val action = program.primaryGuideAction(channel.archiveCovers(program, now), now)
                val cellStartAt = grid.originAt + placement.offsetMs
                GuideProgrammeCell(
                    title = program.title,
                    timeText = timeText,
                    timeWidth = timeWidth,
                    width = width,
                    availability = availability,
                    liveElapsed = if (availability == ProgrammeAvailability.Live) {
                        (GuideGridDpPerMinute * ((now - cellStartAt).coerceAtLeast(0L) / 60_000f)).coerceAtMost(width)
                    } else {
                        null
                    },
                    onClick = { runGuideProgrammeAction(channel, program, viewModel, onRecordIntent, onRecordRequest, grid.onOpen) },
                    onFocused = { onProgramFocused(channel, program) },
                    modifier = Modifier
                        .offset(x = GuideGridDpPerMinute * (placement.offsetMs / 60_000f))
                        .focusRequester(requesters.getOrPut(program.startAt) { FocusRequester() })
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.DirectionUp -> grid.onVerticalMove(channel.id, -1)
                                Key.DirectionDown -> grid.onVerticalMove(channel.id, 1)
                                Key.DirectionRight, Key.DirectionLeft -> {
                                    val step = if (event.key == Key.DirectionRight) 1 else -1
                                    val target = shown.getOrNull(placement.index + step)
                                        ?.takeIf { it.endAt > grid.windowStartAt && it.startAt < grid.windowEndAt }
                                        ?: return@onPreviewKeyEvent false
                                    val origin = guideGridOriginShowing(
                                        target, grid.originAt, grid.spanMs, grid.windowStartAt, grid.windowEndAt,
                                    )
                                    grid.onMove(origin, guideGridAnchorAfterMove(target, origin))
                                    pendingFocusStart = target.startAt
                                    true
                                }
                                else -> false
                            }
                        }
                        .browseJourneyFocusTarget(guideProgramFocusKey(channel.id, program))
                        .semantics { stateDescription = action.guideStateDescription() }
                        .testTag(GuideScreenTestTags.programCard(program.id)),
                )
            }
        }
    }
}

/** Phones and tablets: one programme in a channel's strip. */
@Composable
private fun ProgramCard(
    channel: MediaEntry,
    program: Program,
    viewModel: AppViewModel,
    now: Long,
    onRecordIntent: () -> Unit,
    cardWidth: Dp,
    onProgramFocused: (MediaEntry, Program?) -> Unit,
    onRecordRequest: ((MediaEntry, Program) -> Unit)?,
    modifier: Modifier = Modifier,
    focusScale: Float? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val action = program.primaryGuideAction(channel.archiveCovers(program, now), now)
    val timeText = "${formatTime(program.startAt)}–${formatTime(program.endAt)}"
    val timeStyle = MaterialTheme.typography.labelMedium
    val timeMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val timeWidth = remember(timeText, timeStyle, density) {
        with(density) { timeMeasurer.measure(timeText, timeStyle, softWrap = false, maxLines = 1).size.width.toDp() }
    }
    val cells = guideCardCells(cardWidth, timeWidth)
    val cardHeight = (if (deviceClass.isTelevision) 94.dp else 84.dp) * LocalDensity.current.fontScale.coerceAtLeast(1f)
    FocusSurface(
        onClick = { runGuideProgrammeAction(channel, program, viewModel, onRecordIntent, onRecordRequest) },
        onFocusChanged = { focused -> if (focused) onProgramFocused(channel, program) },
        selected = action == ProgramGuideAction.PlayCurrent,
        focusScaleOverride = focusScale,
        modifier = modifier
            .width(cardWidth)
            .heightIn(min = cardHeight)
            .browseJourneyFocusTarget(guideProgramFocusKey(channel.id, program))
            .semantics { stateDescription = action.guideStateDescription() }
            .testTag(GuideScreenTestTags.programCard(program.id)),
    ) {
        if (cells.title) Column(Modifier.fillMaxSize().padding(GuideCardPadding), verticalArrangement = Arrangement.SpaceBetween) {
            // A narrow cell keeps the title on one line with an ellipsis rather than breaking a word.
            Text(
                program.title,
                maxLines = cells.titleLines,
                softWrap = cells.titleLines > 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold,
            )
            if (cells.time) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(timeText, maxLines = 1, softWrap = false, style = timeStyle)
                Spacer(Modifier.weight(1f))
                if (cells.icon) Icon(
                    when (action) {
                        ProgramGuideAction.PlayCurrent -> Icons.Rounded.PlayArrow
                        // Replay, not play: a past programme starts again from its beginning.
                        ProgramGuideAction.PlayCatchup -> Icons.Rounded.Replay
                        ProgramGuideAction.Record -> Icons.Rounded.Schedule
                        ProgramGuideAction.Details -> Icons.Rounded.Tv
                    },
                    null,
                    Modifier.size(17.dp),
                )
            }
        }
    }
}

/** OK on a programme, decided when it is pressed: play live, replay from the start, record or the channel. */
private fun runGuideProgrammeAction(
    channel: MediaEntry,
    program: Program,
    viewModel: AppViewModel,
    onRecordIntent: () -> Unit,
    onRecordRequest: ((MediaEntry, Program) -> Unit)?,
    onOpen: () -> Unit = {},
) {
    val at = System.currentTimeMillis()
    when (program.primaryGuideAction(channel.archiveCovers(program, at), at)) {
        ProgramGuideAction.PlayCurrent -> {
            onOpen()
            viewModel.requestPlay(channel.id, null)
        }
        ProgramGuideAction.PlayCatchup -> {
            onOpen()
            viewModel.requestPlay(channel.id, program)
        }
        ProgramGuideAction.Record -> if (onRecordRequest != null) {
            onRecordRequest(channel, program)
        } else {
            runRecordingAction(onRecordIntent) {
                viewModel.recordProgram(channel, program)
            }
        }
        ProgramGuideAction.Details -> {
            onOpen()
            viewModel.openDetails(channel.id)
        }
    }
}

private fun ProgramGuideAction.guideStateDescription(): String = when (this) {
    ProgramGuideAction.PlayCurrent -> "Play live"
    ProgramGuideAction.PlayCatchup -> "Play catchup"
    ProgramGuideAction.Record -> "Record"
    ProgramGuideAction.Details -> "View channel details"
}

internal enum class ProgramGuideAction {
    PlayCurrent,
    PlayCatchup,
    Record,
    Details,
}

internal fun Program.primaryGuideAction(hasCatchup: Boolean, now: Long): ProgramGuideAction =
    when {
        startAt > now -> ProgramGuideAction.Record
        isNow(now) -> ProgramGuideAction.PlayCurrent
        hasCatchup -> ProgramGuideAction.PlayCatchup
        else -> ProgramGuideAction.Details
    }

@Composable
fun SearchScreen(state: AppUiState, viewModel: AppViewModel) {
    val assistance by viewModel.searchAssistance.state.collectAsStateWithLifecycle()
    val television = LocalAppDeviceClass.current.isTelevision
    val searchQueryFocusRequester = remember { FocusRequester() }
    val searchContentFocusRequester = remember { FocusRequester() }
    CompositionLocalProvider(LocalSearchAssistanceUi provides if (television) SearchAssistanceUi(
        data = assistance,
        request = { query, type -> viewModel.searchAssistance.request(query, type, providerId = state.selectedProviderId) },
        submit = viewModel::submitSearchQuery,
        delete = viewModel.searchAssistance::delete,
        providerId = state.selectedProviderId,
        selectType = viewModel.searchAssistance::useFilter,
        queryFocusRequester = searchQueryFocusRequester,
        firstContentFocusRequester = searchContentFocusRequester,
    ) else null) {
        SearchContent(
            state = state,
            onSearchQueryChange = if (television) viewModel::submitSearchQuery else viewModel::setSearchQuery,
            // TV searches on every key press; only a chosen query or opened result is remembered.
            onTypeSearchQuery = viewModel::setSearchQuery,
            readSearchQuery = { viewModel.state.value.searchQuery },
            onRetrySearch = viewModel::retrySearch,
            onEntryClick = viewModel::selectSearchResult,
            onOpenEditions = viewModel::openSearchEditions,
            resolvePreviewPlayback = viewModel::resolveDiscoveryPreviewPlayback,
            onPreviewQualityObserved = viewModel::recordPreviewVideoQuality,
        )
    }
}

@Composable
internal fun SearchContent(
    state: AppUiState,
    onSearchQueryChange: (String) -> Unit,
    onRetrySearch: () -> Unit = { onSearchQueryChange(state.searchQuery) },
    onEntryClick: (MediaEntry) -> Unit,
    onOpenEditions: (List<MediaEntry>) -> Unit = {},
    resolvePreviewPlayback: suspend (String) -> PlaybackSpec = {
        error("Discovery preview playback is unavailable")
    },
    onPreviewQualityObserved: (PlaybackSpec, PreviewVideoQuality) -> Unit = { _, _ -> },
    onTypeSearchQuery: (String) -> Unit = onSearchQueryChange,
    readSearchQuery: () -> String = { state.searchQuery },
) {
    val deviceClass = LocalAppDeviceClass.current
    val providerName = state.providers.firstOrNull { it.id == state.selectedProviderId }?.name
    if (deviceClass.isTelevision) {
        TvSearchBrowse(
            state = state,
            providerName = providerName,
            providerLabels = state.providers.associate { provider -> provider.id to provider.name },
            onSearchQueryChange = onSearchQueryChange,
            onRetrySearch = onRetrySearch,
            onEntryClick = onEntryClick,
            onOpenEditions = onOpenEditions,
            resolvePreviewPlayback = resolvePreviewPlayback,
            onPreviewQualityObserved = onPreviewQualityObserved,
            modifier = Modifier.fillMaxSize(),
            onTypeQuery = onTypeSearchQuery,
            readQuery = readSearchQuery,
        )
        return
    }
    val gridMinWidth = 180.dp
    val presentationCache = remember(state.accountBoundaryEpoch, state.selectedProviderId) {
        MediaPresentationCache(parseBatch = NativeTitleParser::parseBatch)
    }
    val preparation by rememberPreparedTvBrowseProjection(
        Triple(state.accountBoundaryEpoch, state.selectedProviderId, state.searchQuery),
        SearchGridProjection(),
        state.searchResults,
    ) {
        val entries = state.searchResults.distinctBy(MediaEntry::id)
        val presentations = presentationCache.presentations(entries)
        val byId = entries.mapIndexed { index, entry -> entry.id to presentations[index] }.toMap()
        val groups = groupSearchResults(entries) { byId.getValue(it.id) }
        SearchGridProjection(groups, groups.associateBy { it.primary.id }, byId)
    }
    val groups = preparation.projection.groups
    val groupsById = preparation.projection.groupsById
    Column(Modifier.fillMaxSize()) {
        SectionTitle("Search", providerName ?: "All connected providers")
        SearchTextField(
            value = state.searchQuery,
            onValueChange = onSearchQueryChange,
            label = providerName?.let { "Search $it" } ?: "Search all providers",
            modifier = Modifier
                .padding(vertical = searchControlVerticalPadding(deviceClass))
                .contentFocusTarget()
                .fillMaxWidth(),
            testTag = SearchTestTags.GlobalQuery,
        )
        Spacer(Modifier.height(14.dp))
        when {
            state.searchQuery.isBlank() -> EmptyState(
                "Find a channel or title",
                "Search live TV, movies, series, and episodes across connected providers.",
                Modifier.fillMaxSize(),
            )
            groups.isNotEmpty() -> {
                InlineRefreshStatus(state.searchLoading, state.searchError, onRetrySearch)
                MediaGrid(
                    entries = groups.map(SearchResultGroup::primary),
                    preparedPresentations = preparation.projection.presentationsById,
                    programs = state.searchPrograms,
                    columnsMinWidth = gridMinWidth,
                    resetKey = state.selectedProviderId to state.searchQuery,
                    modifier = Modifier.weight(1f).focusGroup(),
                    onEntryClick = { entry ->
                        val editions = groupsById[entry.id]?.editions.orEmpty()
                        if (editions.size > 1) onOpenEditions(editions) else onEntryClick(entry)
                    },
                )
            }
            state.searchLoading || preparation.preparing -> LoadingPane("Searching library")
            state.searchError != null -> ContentFocusEmptyState("Search failed", state.searchError, Modifier.fillMaxSize()) { focusModifier ->
                FilledTonalButton(
                    onClick = onRetrySearch,
                    modifier = focusModifier.testTag(SearchTestTags.Retry),
                ) {
                    Text("Retry")
                }
            }
            else -> EmptyState("No matches", "Try a shorter title or a different spelling.", Modifier.fillMaxSize())
        }
    }
}

private data class SearchGridProjection(
    val groups: List<SearchResultGroup> = emptyList(),
    val groupsById: Map<String, SearchResultGroup> = emptyMap(),
    val presentationsById: Map<String, MediaPresentation> = emptyMap(),
)

/** LIVE sources stay flat on TV even within a mixed search; film/series edition grouping is unchanged. */
internal fun tvSearchResultGroups(entries: List<MediaEntry>, presentation: (MediaEntry) -> MediaPresentation = { it.mediaPresentation() }): List<SearchResultGroup> {
    val editionGroups = groupSearchResults(entries.filterNot(MediaEntry::isLive), presentation)
    val byEdition = editionGroups.flatMap { group -> group.editions.map { it.id to group } }.toMap()
    return entries.distinctBy(MediaEntry::id).map { entry ->
        if (entry.isLive) SearchResultGroup(entry, listOf(entry)) else byEdition.getValue(entry.id)
    }.distinctBy { it.primary.id }
}

internal data class SearchResultGroup(val primary: MediaEntry, val editions: List<MediaEntry>)

/** Related provider editions share one result while every playable source remains selectable. */
internal fun groupSearchResults(
    entries: List<MediaEntry>,
    presentation: (MediaEntry) -> MediaPresentation = { it.mediaPresentation() },
): List<SearchResultGroup> =
    groupedExactMediaCandidates(entries, presentation).map { editions -> SearchResultGroup(editions.first(), editions) }

internal fun searchResultMetadata(
    entry: MediaEntry,
    editions: List<MediaEntry> = listOf(entry),
    presentation: (MediaEntry) -> MediaPresentation = { it.mediaPresentation() },
): String = (listOf(entry.type.displayName()) + searchEditionFacts(entry, editions, presentation)).joinToString(" · ")

/** What tells a film or series and its provider editions apart: languages, country and year. */
internal fun searchEditionFacts(
    entry: MediaEntry,
    editions: List<MediaEntry> = listOf(entry),
    presentation: (MediaEntry) -> MediaPresentation = { it.mediaPresentation() },
): List<String> = buildList {
    editions.flatMap { presentation(it).tags }
        .filter { it.kind == dev.mohamed.openiptv.domain.ProviderTitleTagKind.LANGUAGE }
        .map { it.value }
        .distinct()
        .takeIf(List<String>::isNotEmpty)
        ?.joinToString("/")
        ?.let { add(it) }
    val parsed = presentation(entry)
    parsed.countryCode?.let(::add)
    entry.cardYearLabel(parsed)?.let(::add)
}

internal data class SearchResultSection(
    val type: ContentType,
    val entries: List<MediaEntry>,
)

internal val searchResultTypeOrder = listOf(ContentType.LIVE, ContentType.MOVIE, ContentType.SERIES, ContentType.EPISODE)

// Linked grouping keeps the first result's type first and preserves source
// order within each section. Presentation must not invent a second relevance score.
internal fun searchResultSections(entries: List<MediaEntry>): List<SearchResultSection> =
    entries.groupBy(MediaEntry::type).map { (type, items) -> SearchResultSection(type, items) }

internal fun searchResultTypesByRelevance(entries: List<MediaEntry>): List<ContentType> =
    searchResultSections(entries).map(SearchResultSection::type)

@Composable
internal fun SearchTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    testTag: String? = null,
    searchType: ContentType? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val taggedModifier = if (testTag == null) modifier else modifier.testTag(testTag)
    if (deviceClass.isTelevision) {
        val assistance = LocalSearchAssistanceUi.current.takeIf { testTag == SearchTestTags.GlobalQuery }
        TvEditableField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            placeholder = "Type to search",
            modifier = taggedModifier
                .then(assistance?.queryFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
                .focusProperties {
                    if (value.isBlank() && assistance != null &&
                        (assistance.data.recentSearches.isNotEmpty() || assistance.data.suggestions.isNotEmpty())) {
                        assistance.firstContentFocusRequester?.let { down = it }
                    }
                },
            fieldKey = testTag,
            finalImeAction = ImeAction.Search,
            doneText = "Search",
            searchPresentation = true,
            onDraftChange = assistance?.let { bindings -> { draft: String -> bindings.request(draft, searchType) } },
            suggestions = if (assistance == null) null else { draft, submit, fieldRequester, firstRequester ->
                TvSearchSuggestionPanel(draft, submit, fallbackFocusRequester = fieldRequester, firstFocusRequester = firstRequester)
            },
        )
        return
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = taggedModifier,
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = if (value.isNotBlank()) {
            {
                IconButton(onClick = { onValueChange("") }, modifier = Modifier.testTag(SearchTestTags.ClearQuery)) {
                    Icon(Icons.Rounded.Clear, "Clear search")
                }
            }
        } else {
            null
        },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
    )
}

@Composable
fun DetailsScreen(
    state: DetailsState,
    viewModel: AppViewModel,
    onRecordIntent: () -> Unit = {},
    providerLabels: Map<Long, String> = emptyMap(),
    /** Record and Multiview open a second stream; false on an account that allows one. */
    secondStreamActionsAvailable: Boolean = true,
    versionTrackFacts: Map<String, MeasuredTracks> = emptyMap(),
    subtitleLanguage: String = "",
) {
    if (state.loading) {
        ContentFocusLoadingPane("Loading details")
        return
    }
    if (state.error != null) {
        ContentFocusEmptyState("Details unavailable", state.error, Modifier.fillMaxSize()) { focusModifier ->
            FilledTonalButton(
                onClick = viewModel::retryDetails,
                modifier = focusModifier.testTag(DetailsTestTags.Retry),
            ) {
                Icon(Icons.Rounded.Refresh, null)
                Text("Retry", Modifier.padding(start = 8.dp))
            }
        }
        return
    }
    val entry = state.entry
    if (entry == null) {
        ContentFocusEmptyState("Item unavailable", "It may have been removed by the provider.", Modifier.fillMaxSize())
        return
    }
    LaunchedEffect(entry.id) { viewModel.onDetailsVisible(entry) }
    // The series' Skip filler switch is this viewer's own, kept per series.
    var skipFiller by remember(entry.id) {
        mutableStateOf(entry.type == ContentType.SERIES && viewModel.seriesSkipsFiller(entry.id))
    }
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val televisionVersionNavigation = LocalAppDeviceClass.current.isTelevision
    DetailsContent(
        entry = entry,
        programs = state.programs,
        programsLoaded = state.programsLoaded,
        series = state.series,
        skipFiller = skipFiller,
        onSkipFillerChange = { enabled -> skipFiller = viewModel.setSeriesSkipsFiller(entry.id, enabled) },
        seriesLoading = state.seriesLoading,
        seriesError = state.seriesError,
        seriesVersions = state.seriesVersions,
        seriesVersionsLoading = state.seriesVersionsLoading,
        seriesVersionsError = state.seriesVersionsError,
        seriesVersionProviderLabels = providerLabels,
        onOpenSeriesVersion = { version ->
            val sourceRouteKey = "details:${entry.id}"
            if (televisionVersionNavigation && journeyRouteKey == sourceRouteKey &&
                viewModel.state.value.route == AppRoute.Details(entry.id) && version.id != entry.id
            ) {
                // Capture the user's row before outgoing Lazy focus cleanup can choose a neighbor.
                journeyState?.retainFocusForDeparture(sourceRouteKey, seriesVersionFocusKey(version.id))
            }
            viewModel.openDetails(version.id)
        },
        onRetrySeriesVersions = viewModel::retrySeriesVersions,
        versionTrackFacts = versionTrackFacts,
        subtitleLanguage = subtitleLanguage,
        onVersionsVisible = { ids -> viewModel.readVersionHeaders(entry.id, ids) },
        onVersionsHidden = viewModel::stopVersionHeaderReads,
        onPlay = { viewModel.requestPlay(entry) },
        onPlayFromStart = { viewModel.requestPlayFromStart(entry) },
        onToggleFavorite = { viewModel.toggleFavorite(entry.id, state.recommendationOrigin) },
        contentRating = state.contentRating,
        ratingSaving = state.ratingSaving,
        onContentRating = { rating -> viewModel.setContentRating(entry, rating) },
        onRecordNow = if (secondStreamActionsAvailable) {
            {
                runRecordingAction(onRecordIntent) {
                    viewModel.recordNow(entry)
                }
            }
        } else {
            null
        },
        onOpenMultiView = if (secondStreamActionsAvailable) ({ viewModel.openMultiView(entry) }) else null,
        onPlayEpisode = { episode -> viewModel.requestPlayEpisode(episode, entry) },
        onPlayEpisodeFromStart = { episode -> viewModel.requestPlayEpisodeFromStart(episode, entry) },
        onMarkEpisodeWatched = { episode -> viewModel.markEpisodeWatched(episode, entry) },
        onMarkEpisodeUnwatched = { episode -> viewModel.markEpisodeUnwatched(episode, entry) },
        onPlayProgram = { program -> viewModel.requestPlay(entry, program) },
        onRecordProgram = { program ->
            runRecordingAction(onRecordIntent) {
                viewModel.recordProgram(entry, program)
            }
        },
        onOpenDetails = { viewModel.openDetails(entry.id) },
        onRetrySeries = viewModel::retrySeriesDetails,
        requestInitialActionFocus = true,
        onMessage = viewModel::showUserMessage,
    )
}

internal fun shouldRequestDetailsInitialActionFocus(
    requested: Boolean,
    restoringJourneyFocus: Boolean,
    journeyRestoreObserved: Boolean,
    seriesStillLoading: Boolean,
    playableEpisodeAvailable: Boolean = false,
): Boolean = requested &&
    !restoringJourneyFocus &&
    !journeyRestoreObserved &&
    (!seriesStillLoading || playableEpisodeAvailable)

// TV's default focus pivot scrolls even fully visible buttons to 30% of the
// screen. On details that pushes the title out of view merely by moving between
// Play and Favorite. Scroll only as far as necessary to expose the target.
@Suppress("OVERRIDE_DEPRECATION")
private val TvDetailsBringIntoViewSpec = object : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        when {
            size > containerSize -> offset
            offset < 0f -> offset
            offset + size > containerSize -> offset + size - containerSize
            else -> 0f
        }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DetailsContent(
    entry: MediaEntry,
    programs: List<Program>,
    series: SeriesDetails?,
    onPlay: () -> Unit,
    onPlayFromStart: () -> Unit = {},
    onToggleFavorite: () -> Unit,
    /** Null hides Record on a live channel, as on an account that plays one stream. */
    onRecordNow: (() -> Unit)?,
    /** Null hides Multiview on a live channel. */
    onOpenMultiView: (() -> Unit)?,
    onPlayEpisode: (Episode) -> Unit,
    onPlayProgram: (Program?) -> Unit,
    onRecordProgram: (Program) -> Unit,
    /** No longer used here: a programme that cannot be watched now explains itself via [onMessage]. */
    @Suppress("UNUSED_PARAMETER") onOpenDetails: () -> Unit,
    seriesLoading: Boolean = false,
    seriesError: String? = null,
    onRetrySeries: () -> Unit = {},
    onMarkEpisodeWatched: (Episode) -> Unit = {},
    onMarkEpisodeUnwatched: (Episode) -> Unit = {},
    onPlayEpisodeFromStart: (Episode) -> Unit = {},
    requestInitialActionFocus: Boolean = false,
    seriesVersions: List<MediaEntry> = emptyList(),
    seriesVersionsLoading: Boolean = false,
    seriesVersionsError: String? = null,
    seriesVersionProviderLabels: Map<Long, String> = emptyMap(),
    onOpenSeriesVersion: (MediaEntry) -> Unit = {},
    onRetrySeriesVersions: () -> Unit = {},
    versionTrackFacts: Map<String, MeasuredTracks> = emptyMap(),
    subtitleLanguage: String = "",
    /** Other versions is on screen (TV movies): the listed copies may have their headers read. */
    onVersionsVisible: (List<String>) -> Unit = {},
    onVersionsHidden: () -> Unit = {},
    contentRating: ContentRating? = null,
    ratingSaving: Boolean = false,
    onContentRating: ((ContentRating?) -> Unit)? = null,
    /** A short message for the app's snackbar, e.g. when no app can open a trailer. */
    onMessage: (String) -> Unit = {},
    /** False while a live channel's guide is still being read. */
    programsLoaded: Boolean = true,
    /** The series' Skip filler switch: Resume and Play pass over skippable filler and recaps. */
    skipFiller: Boolean = false,
    /** Null leaves the switch out. */
    onSkipFillerChange: ((Boolean) -> Unit)? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val directM3uSeries = entry.isDirectM3uSeries()
    val completeEpisodeCount = if (seriesLoading) 0 else series?.seasons?.values?.sumOf(List<Episode>::size) ?: 0
    LaunchedEffect(entry.id, completeEpisodeCount > 0) {
        if (completeEpisodeCount == 0) return@LaunchedEffect
        withFrameNanos { }
        DetailsOpenTiming.reportFirstCompleteFrame(entry.id, completeEpisodeCount)
    }
    val versions = remember(entry.id, seriesVersions) {
        seriesVersions.filter { it.id != entry.id && it.type == entry.type && !it.hidden && !it.userHidden }
            .distinctBy(MediaEntry::id)
    }
    if (deviceClass.isTelevision && entry.type == ContentType.SERIES && !directM3uSeries) {
        // TV series use the split view; phones, wide layouts, movies and channels keep this list.
        TvSeriesDetails(
            entry = entry,
            series = series,
            seriesLoading = seriesLoading,
            seriesError = seriesError,
            onRetrySeries = onRetrySeries,
            onPlayEpisode = onPlayEpisode,
            onPlayEpisodeFromStart = onPlayEpisodeFromStart,
            onToggleFavorite = onToggleFavorite,
            onMarkEpisodeWatched = onMarkEpisodeWatched,
            onMarkEpisodeUnwatched = onMarkEpisodeUnwatched,
            requestInitialActionFocus = requestInitialActionFocus,
            versions = versions,
            versionsLoading = seriesVersionsLoading,
            versionsError = seriesVersionsError,
            versionProviderLabels = seriesVersionProviderLabels,
            onOpenVersion = onOpenSeriesVersion,
            onRetryVersions = onRetrySeriesVersions,
            contentRating = contentRating,
            ratingSaving = ratingSaving,
            onContentRating = onContentRating,
            skipFiller = skipFiller,
            onSkipFillerChange = onSkipFillerChange,
        )
        return
    }
    if (deviceClass.isTelevision && entry.type == ContentType.MOVIE) {
        // TV movies follow the series start column; phones, wide layouts and channels keep this list.
        TvMovieDetails(
            entry = entry,
            onPlay = onPlay,
            onPlayFromStart = onPlayFromStart,
            onToggleFavorite = onToggleFavorite,
            requestInitialActionFocus = requestInitialActionFocus,
            contentRating = contentRating,
            ratingSaving = ratingSaving,
            onContentRating = onContentRating,
            onMessage = onMessage,
            versions = versions,
            versionsLoading = seriesVersionsLoading,
            versionsError = seriesVersionsError,
            versionProviderLabels = seriesVersionProviderLabels,
            onOpenVersion = onOpenSeriesVersion,
            onRetryVersions = onRetrySeriesVersions,
            versionTrackFacts = versionTrackFacts,
            subtitleLanguage = subtitleLanguage,
            onVersionsVisible = onVersionsVisible,
            onVersionsHidden = onVersionsHidden,
        )
        return
    }
    val fontScale = LocalDensity.current.fontScale
    val presentation = remember(entry) { entry.mediaPresentation() }
    val subtitleDetailBadge = entry.subtitleDetailBadgeLabel()
    val technicalInfoDetailLabel = series?.videoQualityDetailLabel() ?: entry.videoQualityDetailLabel()
    val detailsNow = if (entry.isLive) rememberProgrammeGuideNow() else System.currentTimeMillis()
    val seriesHasEpisodes = series?.seasons?.values?.any(List<Episode>::isNotEmpty) == true
    val skipFillerLine = remember(series) { series?.seasons?.values?.flatten()?.let { skipFillerSummary(it) } }
    val detailsListState = rememberLazyListState()
    val seasonListState = rememberLazyListState()
    // A live channel's schedule by local day, back to the start of its catch-up archive.
    val schedule = remember(entry, programs, detailsNow) {
        if (entry.isLive) entry.detailsSchedule(programs, detailsNow) else emptyList()
    }
    val scheduleToday = schedule.firstOrNull { detailsNow >= it.startAt && detailsNow < it.endAt }?.startAt
        ?: detailsNow
    // Null follows today, so a Details left open past midnight moves on with the clock.
    var selectedScheduleDay by rememberSaveable(entry.id) { mutableStateOf<Long?>(null) }
    val displayedScheduleDay = schedule.displayedDay(selectedScheduleDay, detailsNow)
    val displayedScheduleDayIndex = schedule.indexOfFirst { it.startAt == displayedScheduleDay?.startAt }
    val scheduleDayListState = rememberLazyListState(
        initialFirstVisibleItemIndex = (displayedScheduleDayIndex - 1).coerceAtLeast(0),
    )
    val selectedScheduleDayRequester = remember(entry.id) { FocusRequester() }
    val scheduleScope = rememberCoroutineScope()
    val scheduleNavigator = remember(entry.id, scheduleDayListState, detailsListState, scheduleScope) {
        DetailsLazyFocusNavigator(scheduleScope, scheduleDayListState, detailsListState)
    }
    DisposableEffect(scheduleNavigator) { onDispose(scheduleNavigator::cancel) }
    LaunchedEffect(displayedScheduleDayIndex, scheduleDayListState) {
        // A day chosen for Back from the player keeps its chip in view.
        if (displayedScheduleDayIndex < 0) return@LaunchedEffect
        if (scheduleDayListState.layoutInfo.visibleItemsInfo.none { it.index == displayedScheduleDayIndex }) {
            scheduleDayListState.requestScrollToItem((displayedScheduleDayIndex - 1).coerceAtLeast(0))
        }
    }
    /** Down from the day chips: the programme on air today, otherwise the day's first. */
    fun focusScheduleEntryRow(): Boolean {
        val day = displayedScheduleDay?.takeIf { programsLoaded } ?: return false
        val position = day.entryRowIndex(System.currentTimeMillis()) ?: return false
        // The day's rows end the list, so their indexes count back from its last item.
        val index = detailsListState.layoutInfo.totalItemsCount - day.rows.size + position
        if (index < 0) return false
        scheduleNavigator.focusRow(day.rows[position].id, index)
        return true
    }
    val orderedSeasons = series?.seasons
        ?.filterValues(List<Episode>::isNotEmpty)
        ?.keys
        ?.sorted()
        .orEmpty()
    val seriesPrimaryEpisode = series?.preferredEpisode(skipFiller)
    var selectedSeason by rememberSaveable(entry.id) { mutableIntStateOf(0) }
    var seasonSelectionChanged by rememberSaveable(entry.id) { mutableStateOf(false) }
    val defaultSeason = seriesPrimaryEpisode?.seasonNumber ?: orderedSeasons.firstOrNull() ?: 0
    val displayedSeason = selectedSeason.takeIf(orderedSeasons::contains) ?: defaultSeason
    LaunchedEffect(entry.id, deviceClass, displayedSeason, detailsListState) {
        if (deviceClass.isTelevision) return@LaunchedEffect
        detailsListState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                seasonSelectionChanged = true
                selectedSeason = displayedSeason
            }
        }
    }
    val primaryActionFocusRequester = remember(entry.id) { FocusRequester() }
    LaunchedEffect(orderedSeasons, seriesPrimaryEpisode?.id, seasonSelectionChanged) {
        if (orderedSeasons.isEmpty()) return@LaunchedEffect
        if (!seasonSelectionChanged || selectedSeason !in orderedSeasons) {
            selectedSeason = defaultSeason
        }
    }
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val restoringJourneyFocus = journeyState != null &&
        journeyRouteKey != null &&
        journeyState.pendingFocusRestore(journeyRouteKey) != null
    var journeyRestoreObserved by rememberSaveable(entry.id) {
        mutableStateOf(restoringJourneyFocus)
    }
    LaunchedEffect(restoringJourneyFocus) {
        if (restoringJourneyFocus) journeyRestoreObserved = true
    }
    val pendingJourneyFocus = journeyRouteKey?.let { journeyState?.pendingFocusRestore(it) }
    // Remembered: on TV every day chip focused recomposes this screen, and a week of programmes
    // is a few hundred keys.
    val availableJourneyTargets = remember(schedule, series, versions) {
        buildSet {
            schedule.forEach { day -> day.rows.forEach { add("program:${it.id}") } }
            series?.seasons?.values?.flatten()?.forEach { add("episode:${it.id}") }
            versions.forEach { add(seriesVersionFocusKey(it.id)) }
        }
    }
    // A programme row can only be restored once the guide read has answered.
    val detailsRowsLoading = seriesLoading || (entry.isLive && !programsLoaded)
    LaunchedEffect(detailsRowsLoading, seriesVersionsLoading, pendingJourneyFocus, availableJourneyTargets, journeyRouteKey) {
        val routeKey = journeyRouteKey ?: return@LaunchedEffect
        if (
            shouldDiscardDetailsJourneyFocus(
                pendingJourneyFocus, availableJourneyTargets, detailsRowsLoading, seriesVersionsLoading,
            )
        ) {
            journeyState?.fallbackFocusRestore(routeKey, null)
        }
    }
    // Back from the player: show the day of the programme that was playing and compose its row,
    // so its journey target can take focus.
    val pendingScheduleProgramId = pendingJourneyFocus?.takeIf { it.startsWith("program:") }?.removePrefix("program:")
    LaunchedEffect(pendingScheduleProgramId, schedule, programsLoaded) {
        val id = pendingScheduleProgramId ?: return@LaunchedEffect
        if (!programsLoaded) return@LaunchedEffect
        val day = schedule.dayListing(id, displayedScheduleDay?.startAt) ?: return@LaunchedEffect
        if (day.startAt != displayedScheduleDay?.startAt) selectedScheduleDay = day.startAt
        // One frame recomposes with that day; the next has measured it.
        withFrameNanos { }
        withFrameNanos { }
        val index = detailsListState.layoutInfo.totalItemsCount - day.rows.size +
            day.rows.indexOfFirst { it.id == id }
        if (index >= 0 && detailsListState.layoutInfo.visibleItemsInfo.none { it.index == index }) {
            detailsListState.scrollToItem((index - 1).coerceAtLeast(0))
        }
    }
    val requestActionFocus = shouldRequestDetailsInitialActionFocus(
        requested = requestInitialActionFocus,
        restoringJourneyFocus = restoringJourneyFocus,
        journeyRestoreObserved = journeyRestoreObserved,
        seriesStillLoading = entry.type == ContentType.SERIES && !directM3uSeries && seriesLoading,
        playableEpisodeAvailable = seriesPrimaryEpisode != null,
    )
    var initialActionFocusHandled by remember(entry.id) { mutableStateOf(false) }
    LaunchedEffect(entry.id, requestActionFocus, deviceClass.isTelevision) {
        if (!requestActionFocus || !deviceClass.isTelevision || initialActionFocusHandled) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { primaryActionFocusRequester.requestFocus() }.getOrDefault(false)) {
                initialActionFocusHandled = true
                return@LaunchedEffect
            }
        }
    }
    val defaultBringIntoViewSpec = LocalBringIntoViewSpec.current
    CompositionLocalProvider(
        LocalBringIntoViewSpec provides if (deviceClass.isTelevision) {
            TvDetailsBringIntoViewSpec
        } else {
            defaultBringIntoViewSpec
        },
    ) {
    LazyColumn(
        state = detailsListState,
        modifier = Modifier.fillMaxSize().testTag(DetailsTestTags.ContentList),
        contentPadding = PaddingValues(bottom = 40.dp),
        verticalArrangement = Arrangement.spacedBy(if (deviceClass.isTelevision) 12.dp else 18.dp),
    ) {
        item(key = "hero:${entry.id}", contentType = "details-hero") {
            val artlessTelevisionHero = deviceClass.isTelevision && entry.type != ContentType.SERIES &&
                entry.backdropArtwork().model.isBlank()
            val heroHeight = when {
                artlessTelevisionHero -> maxOf(200.dp, 44.dp + 156.dp * fontScale)
                deviceClass.isTelevision && entry.type == ContentType.SERIES -> maxOf(288.dp, 48.dp + 240.dp * fontScale)
                deviceClass.isTelevision -> 336.dp
                deviceClass == AppDeviceClass.Phone ->
                    310.dp + 72.dp * (fontScale - 1f).coerceAtLeast(0f)
                else -> 310.dp
            }
            val heroBackground = MaterialTheme.colorScheme.background
            Box(
                Modifier.fillMaxWidth()
                    .then(
                        if (artlessTelevisionHero || deviceClass == AppDeviceClass.Phone) {
                            Modifier.heightIn(min = heroHeight)
                        } else {
                            Modifier.height(heroHeight)
                        },
                    )
                    .testTag(DetailsTestTags.Hero),
            ) {
                if (deviceClass.isTelevision && !artlessTelevisionHero) {
                    // Television keeps landscape art at its own proportions on the trailing side
                    // and fades it into the page, instead of stretching or pillarboxing it
                    // across the full width behind the title.
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .fillMaxHeight()
                            .aspectRatio(16f / 9f, matchHeightConstraintsFirst = true),
                    ) {
                        MediaBackdrop(entry, Modifier.matchParentSize(), preferPlaybackThumbnail = true)
                        Box(
                            Modifier
                                .matchParentSize()
                                .background(
                                    Brush.horizontalGradient(
                                        0f to heroBackground,
                                        .22f to heroBackground.copy(alpha = .72f),
                                        .55f to Color.Transparent,
                                    ),
                                )
                                .background(
                                    Brush.verticalGradient(
                                        .45f to Color.Transparent,
                                        1f to heroBackground.copy(alpha = .94f),
                                    ),
                                ),
                        )
                    }
                } else {
                    MediaBackdrop(entry, Modifier.matchParentSize(), preferPlaybackThumbnail = true)
                    Box(
                        Modifier
                            .matchParentSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color.Transparent,
                                        heroBackground.copy(alpha = .34f),
                                        heroBackground.copy(alpha = .96f),
                                    ),
                                ),
                            ),
                    )
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(
                            horizontal = if (deviceClass.isTelevision) 32.dp else 24.dp,
                            vertical = if (deviceClass.isTelevision) 22.dp else 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        presentation.displayTitle,
                        modifier = Modifier
                            .semantics { heading() }
                            .testTag(DetailsTestTags.HeroTitle),
                        style = if (deviceClass.isTelevision) {
                            MaterialTheme.typography.headlineLarge
                        } else {
                            MaterialTheme.typography.displaySmall
                        },
                        fontWeight = FontWeight.Bold,
                        maxLines = if (deviceClass.isTelevision) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        entry.metadataLine(),
                        modifier = Modifier.testTag(DetailsTestTags.HeroMetadata),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (deviceClass.isTelevision && entry.plot.isNotBlank()) {
                        Text(
                            entry.plot,
                            modifier = Modifier.testTag(DetailsTestTags.HeroSynopsis),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    technicalInfoDetailLabel?.let { quality ->
                        DetailsTechnicalBadge(
                            label = quality,
                            modifier = Modifier.testTag(DetailsTestTags.HeroQualityBadge),
                            emphasized = true,
                        )
                    }
                    subtitleDetailBadge?.let { badge ->
                        Text(
                            badge,
                            modifier = Modifier.testTag(DetailsTestTags.HeroSubtitleBadge),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        item(key = "actions:${entry.id}", contentType = "details-actions") {
            DetailsActions(
                entry = entry,
                seriesPrimaryEpisode = seriesPrimaryEpisode,
                onPlay = onPlay,
                onPlaySeriesEpisode = onPlayEpisode,
                onPlayFromStart = onPlayFromStart,
                onToggleFavorite = onToggleFavorite,
                contentRating = contentRating,
                ratingSaving = ratingSaving,
                onContentRating = onContentRating,
                onRecordNow = onRecordNow,
                onOpenMultiView = onOpenMultiView,
                initialFocusRequester = primaryActionFocusRequester,
            )
        }
        if (entry.type == ContentType.SERIES && !directM3uSeries && seriesLoading && !seriesHasEpisodes) {
            item(key = "episodes-loading:${entry.id}", contentType = "details-status") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                        .padding(vertical = 12.dp)
                        .testTag(DetailsTestTags.SeriesLoading),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Text(
                        "Loading episodes…",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (entry.type == ContentType.SERIES && !directM3uSeries && seriesError != null) {
            item(key = "episodes-error:${entry.id}", contentType = "details-status") {
                OutlinedCard(
                    modifier = Modifier
                        .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                        .fillMaxWidth()
                        .testTag(DetailsTestTags.SeriesError),
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = .35f),
                    ),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(Icons.Rounded.Error, null, tint = MaterialTheme.colorScheme.error)
                        Column(Modifier.weight(1f)) {
                            Text(if (seriesHasEpisodes) "Couldn’t update episodes" else "Episodes unavailable", fontWeight = FontWeight.SemiBold)
                            Text(seriesError, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FilledTonalButton(
                            onClick = onRetrySeries,
                            modifier = Modifier.testTag(DetailsTestTags.SeriesRetry),
                        ) {
                            Icon(Icons.Rounded.Refresh, null)
                            Text("Retry", Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
        }
        if (entry.type == ContentType.SERIES && !directM3uSeries && !seriesLoading && seriesError == null && !seriesHasEpisodes) {
            item(key = "episodes-empty:${entry.id}", contentType = "details-status") {
                OutlinedCard(
                    Modifier
                        .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                        .fillMaxWidth()
                        .testTag(DetailsTestTags.SeriesEmpty),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("No episodes available", fontWeight = FontWeight.SemiBold)
                            Text(
                                "The provider did not return a separate episode list for this series.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FilledTonalButton(
                            onClick = onRetrySeries,
                            modifier = Modifier.testTag(DetailsTestTags.SeriesRetry),
                        ) {
                            Icon(Icons.Rounded.Refresh, null)
                            Text("Retry", Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
        }
        series?.takeIf { seriesHasEpisodes }?.let { details ->
            val displayedEpisodes = details.seasons[displayedSeason].orEmpty()
            val episodeCountLabel = "${displayedEpisodes.size} " +
                if (displayedEpisodes.size == 1) "episode" else "episodes"
            item(key = "episodes-title:${entry.id}", contentType = "details-section-title") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = utilityScreenHorizontalPadding(deviceClass)),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Episodes",
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        episodeCountLabel,
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (seriesLoading) {
                        Row(
                            Modifier.testTag(DetailsTestTags.SeriesLoading),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            if (deviceClass != AppDeviceClass.Phone) {
                                Text("Updating episodes…", style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            if (onSkipFillerChange != null && skipFillerLine != null) {
                item(key = "skip-filler:${entry.id}", contentType = "details-skip-filler") {
                    Box(Modifier.padding(horizontal = utilityScreenHorizontalPadding(deviceClass))) {
                        ToggleSetting(
                            title = "Skip filler",
                            description = skipFillerLine,
                            checked = skipFiller,
                            switchModifier = Modifier.testTag(DetailsTestTags.SkipFiller),
                            onChecked = onSkipFillerChange,
                        )
                    }
                }
            }
            item(key = "season-selector:${entry.id}", contentType = "details-season-selector") {
                val seasonRowPadding = detailsFocusRowHorizontalPadding(deviceClass)
                LazyRow(
                    state = seasonListState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup()
                        // Reaching a later season scrolls the row just far enough, which leaves
                        // the first one cut at the screen edge. Fade it instead of clipping it.
                        .horizontalScrollEdgeFade(seasonListState, seasonRowPadding)
                        .testTag(DetailsTestTags.SeasonSelector),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(horizontal = seasonRowPadding, vertical = 6.dp),
                ) {
                    lazyItems(orderedSeasons, key = { it }, contentType = { "details-season-option" }) { season ->
                        FilterChip(
                            selected = season == displayedSeason,
                            onClick = {
                                seasonSelectionChanged = true
                                selectedSeason = season
                            },
                            label = { Text("Season $season") },
                            modifier = Modifier
                                .onFocusChanged { focus ->
                                    if (focus.isFocused) {
                                        seasonSelectionChanged = true
                                        selectedSeason = displayedSeason
                                    }
                                }
                                .testTag(DetailsTestTags.seasonOption(season)),
                        )
                    }
                    item(key = "refresh-episodes", contentType = "details-refresh") {
                        IconButton(onClick = { if (!seriesLoading) onRetrySeries() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh episodes")
                        }
                    }
                }
            }
            lazyItems(displayedEpisodes, key = Episode::id, contentType = { "details-episode" }) { episode ->
                EpisodeRow(
                    episode = episode,
                    series = entry,
                    onClick = { onPlayEpisode(episode) },
                    onMarkWatched = { onMarkEpisodeWatched(episode) },
                    onMarkUnwatched = { onMarkEpisodeUnwatched(episode) },
                    onFocused = {
                        seasonSelectionChanged = true
                        selectedSeason = episode.seasonNumber
                    },
                    technicalInfoLabel = episode.technicalInfoCompactLabel(),
                )
            }
        }
        if (entry.type == ContentType.SERIES) {
            seriesVersionsSection(
                source = entry,
                versions = versions,
                loading = seriesVersionsLoading,
                error = seriesVersionsError,
                providerLabels = seriesVersionProviderLabels,
                deviceClass = deviceClass,
                onOpenVersion = onOpenSeriesVersion,
                onRetry = onRetrySeriesVersions,
            )
        }
        if (entry.plot.isNotBlank() && deviceClass.isTelevision) {
            item(key = "about:${entry.id}", contentType = "details-body") {
                TvDetailsReadingSection(
                    title = "About",
                    containerColor = if (entry.isLive) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                        .testTag("details-about-section"),
                ) {
                    Text(entry.plot, style = MaterialTheme.typography.bodyLarge)
                }
            }
        } else if (entry.plot.isNotBlank()) {
            item(key = "about-title:${entry.id}", contentType = "details-section-title") {
                Text(
                    "About",
                    modifier = Modifier
                        .then(
                            if (deviceClass.isTelevision) {
                                Modifier.padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                            } else {
                                Modifier
                            },
                        )
                        .semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            item(key = "about:${entry.id}", contentType = "details-body") {
                Text(
                    entry.plot,
                    modifier = if (deviceClass.isTelevision) {
                        Modifier.padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                    } else {
                        Modifier
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        item(key = "metadata:${entry.id}", contentType = "details-metadata") {
            Box(Modifier.padding(horizontal = utilityScreenHorizontalPadding(deviceClass))) {
                MetadataBlock(entry)
            }
        }
        if (entry.isLive) {
            // The schedule ends the list: focusScheduleEntryRow and Back from the player count
            // the shown day's rows back from the last item.
            val scheduleSubtitle = entry.detailsScheduleSubtitle(detailsNow)
            item(key = "schedule-title:${entry.id}", contentType = "details-section-title") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                        .padding(top = if (deviceClass.isTelevision) 8.dp else 4.dp)
                        .testTag(DetailsTestTags.ScheduleHeading),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        if (scheduleSubtitle != null) "Catch up" else "Schedule",
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (scheduleSubtitle != null) {
                        Text(
                            scheduleSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            item(key = "schedule-days:${entry.id}", contentType = "details-schedule-days") {
                ScheduleDayChips(
                    days = schedule,
                    displayedDayStart = displayedScheduleDay?.startAt,
                    todayStart = scheduleToday,
                    listState = scheduleDayListState,
                    selectedRequester = selectedScheduleDayRequester,
                    onSelect = { dayStart -> selectedScheduleDay = dayStart },
                    onEnterList = { focusScheduleEntryRow() },
                )
            }
            val scheduleRows = displayedScheduleDay?.rows.orEmpty()
            when {
                !programsLoaded -> item(key = "schedule-loading:${entry.id}", contentType = "details-status") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                            .padding(vertical = 12.dp)
                            .testTag(DetailsTestTags.ScheduleLoading),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        Text("Loading schedule…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                scheduleRows.isEmpty() -> item(key = "schedule-empty:${entry.id}", contentType = "details-body") {
                    Text(
                        if (programs.isEmpty() && scheduleSubtitle == null) {
                            "No programme information is available for this channel."
                        } else {
                            "No listings for this day."
                        },
                        modifier = Modifier
                            .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                            .testTag(DetailsTestTags.ScheduleEmpty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> {
                    if (displayedScheduleDay?.hourBlocks == true) {
                        item(key = "schedule-hour-blocks:${entry.id}", contentType = "details-body") {
                            Text(
                                "No listings for this day — pick an hour to replay",
                                modifier = Modifier
                                    .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                                    .testTag(DetailsTestTags.ScheduleHourBlocksNote),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    lazyItems(scheduleRows, key = { "schedule:${it.id}" }, contentType = { "details-program" }) { program ->
                        ProgrammeRow(
                            entry = entry,
                            program = program,
                            now = detailsNow,
                            navigator = scheduleNavigator,
                            onRecordProgram = onRecordProgram,
                            onPlayProgram = onPlayProgram,
                            onUnavailable = onMessage,
                        )
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun DetailsTechnicalBadge(
    label: String,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
) {
    if (!emphasized) {
        DetailsChip(label, modifier)
        return
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = Color.Black.copy(alpha = .66f),
        contentColor = Color.White,
        border = BorderStroke(1.dp, Color.White.copy(alpha = .26f)),
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DetailsActions(
    entry: MediaEntry,
    seriesPrimaryEpisode: Episode?,
    onPlay: () -> Unit,
    onPlaySeriesEpisode: (Episode) -> Unit,
    onPlayFromStart: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRecordNow: (() -> Unit)?,
    onOpenMultiView: (() -> Unit)?,
    initialFocusRequester: FocusRequester,
    contentRating: ContentRating? = null,
    ratingSaving: Boolean = false,
    onContentRating: ((ContentRating?) -> Unit)? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val televisionDetails = deviceClass.isTelevision && !entry.isLive
    val primaryLabelStyle = MaterialTheme.typography.labelLarge.copy(
        fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold,
    )
    val secondaryLabelStyle = MaterialTheme.typography.labelLarge.copy(
        fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium,
    )
    val actionModifier = if (deviceClass.isTelevision) {
        Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
    } else Modifier
    val primaryActionModifier = if (televisionDetails) {
        Modifier.heightIn(min = 56.dp).widthIn(min = 144.dp).televisionActionFocusOutline()
    } else actionModifier
    val primaryShape = if (televisionDetails) RoundedCornerShape(24.dp) else ButtonDefaults.shape
    val secondaryShape = if (televisionDetails) RoundedCornerShape(24.dp) else ButtonDefaults.outlinedShape
    val primaryPadding = if (televisionDetails) {
        PaddingValues(horizontal = 24.dp, vertical = 8.dp)
    } else ButtonDefaults.ContentPadding
    val directPlaybackAvailable = entry.type != ContentType.SERIES || entry.isDirectM3uSeries()
    val rowModifier = when (deviceClass) {
        AppDeviceClass.Phone -> if (onContentRating != null || entry.isLive || entry.resumePositionMs > 0L || seriesPrimaryEpisode != null) {
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
        } else {
            Modifier
        }
        AppDeviceClass.Wide -> Modifier.focusGroup()
        AppDeviceClass.Television -> Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .focusGroup()
    }
    Row(
        modifier = rowModifier
            .padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
            .testTag(DetailsTestTags.ActionsRow),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (directPlaybackAvailable) {
            Button(
                onClick = onPlay,
                modifier = primaryActionModifier
                    .contentFocusTarget(targetRequester = initialFocusRequester)
                    .testTag(DetailsTestTags.PlayAction),
                shape = primaryShape,
                contentPadding = primaryPadding,
            ) {
                Icon(Icons.Rounded.PlayArrow, null, if (televisionDetails) Modifier.size(24.dp) else Modifier)
                Text(
                    entry.detailsPlayActionLabel(),
                    Modifier.padding(start = 8.dp),
                    style = if (televisionDetails) primaryLabelStyle else LocalTextStyle.current,
                )
            }
        } else if (seriesPrimaryEpisode != null) {
            Button(
                onClick = { onPlaySeriesEpisode(seriesPrimaryEpisode) },
                modifier = primaryActionModifier
                    .contentFocusTarget(targetRequester = initialFocusRequester)
                    .testTag(DetailsTestTags.SeriesContinueAction),
                shape = primaryShape,
                contentPadding = primaryPadding,
            ) {
                Icon(Icons.Rounded.PlayArrow, null, if (televisionDetails) Modifier.size(24.dp) else Modifier)
                Text(
                    seriesPrimaryEpisode.primaryActionLabel(),
                    Modifier.padding(start = 8.dp),
                    style = if (televisionDetails) primaryLabelStyle else LocalTextStyle.current,
                )
            }
        }
        if (directPlaybackAvailable && entry.resumePositionMs > 0L) {
            OutlinedButton(
                onClick = onPlayFromStart,
                modifier = actionModifier.testTag(DetailsTestTags.StartOverAction),
                shape = secondaryShape,
            ) {
                Icon(Icons.Rounded.Replay, null)
                Text(
                    "Start over", Modifier.padding(start = 8.dp),
                    style = if (televisionDetails) secondaryLabelStyle else LocalTextStyle.current,
                )
            }
        }
        OutlinedButton(
            onClick = onToggleFavorite,
            modifier = actionModifier
                .contentFocusTarget(
                    enabled = !directPlaybackAvailable && seriesPrimaryEpisode == null,
                    targetRequester = initialFocusRequester,
                )
                .testTag(DetailsTestTags.FavoriteAction),
            shape = secondaryShape,
        ) {
            Icon(if (entry.favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, null)
            Text(
                if (entry.favorite) "Favorited" else "Favorite", Modifier.padding(start = 8.dp),
                style = if (televisionDetails) secondaryLabelStyle else LocalTextStyle.current,
            )
        }
        if (!entry.isLive && onContentRating != null &&
            !entry.metadata[dev.mohamed.openiptv.provider.CatalogServerProviderClient.METADATA_SERVER_ID].isNullOrBlank()) {
            // Rated in place: the same thumbs as the TV menus, OK on your rating removes it.
            ThumbsRatingInline(
                rating = contentRating,
                saving = ratingSaving,
                onRating = onContentRating,
                modifier = Modifier.testTag(SERIES_RATING_ACTION_TAG),
            )
        }
        if (entry.isLive && onRecordNow != null) {
            FilledTonalButton(onClick = onRecordNow, modifier = actionModifier.testTag(DetailsTestTags.RecordAction)) {
                Icon(Icons.Rounded.Tv, null)
                Text("Record 60 min", Modifier.padding(start = 8.dp))
            }
        }
        if (entry.isLive && onOpenMultiView != null) {
            OutlinedButton(onClick = onOpenMultiView, modifier = actionModifier.testTag(DetailsTestTags.MultiViewAction)) {
                Icon(Icons.Rounded.GridView, null)
                Text("Multiview", Modifier.padding(start = 8.dp))
            }
        }
    }
}

/** Phone and wide episode row; TV series use [TvSeriesDetails]' split-view row. */
@Composable
private fun EpisodeRow(
    episode: Episode,
    series: MediaEntry,
    onClick: () -> Unit,
    onMarkWatched: () -> Unit,
    onMarkUnwatched: () -> Unit,
    onFocused: () -> Unit = {},
    technicalInfoLabel: String? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val watched = episode.isWatched()
    var menuExpanded by remember(episode.id) { mutableStateOf(false) }
    var aboutVisible by remember(episode.id) { mutableStateOf(false) }
    RouteModalActiveEffect(menuExpanded || aboutVisible)
    val title = remember(episode, series.name) {
        episode.rowTitle(seriesTitle = series.mediaPresentation().displayTitle)
    }
    val watchedActionLabel = if (watched) "Mark unwatched" else "Mark watched"
    Row(
        modifier = Modifier
            .padding(horizontal = detailsFocusRowHorizontalPadding(deviceClass))
            .fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FocusSurface(
            onClick = onClick,
            // A long press stays as a shortcut; the visible options button is the discoverable route.
            onLongClick = { menuExpanded = true },
            // Completion changes the available action, not the episode's interaction target.
            retainFocusTarget = true,
            onFocusChanged = { focused -> if (focused) onFocused() },
            focusScaleOverride = 1f,
            animateFocus = false,
            focusedElevation = 0.dp,
            modifier = Modifier
                .weight(1f)
                .browseJourneyFocusTarget("episode:${episode.id}")
                .heightIn(min = 88.dp)
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction("About this episode") {
                            aboutVisible = true
                            true
                        },
                        CustomAccessibilityAction(watchedActionLabel) {
                            if (watched) onMarkUnwatched() else onMarkWatched()
                            true
                        },
                    )
                }
                .testTag(DetailsTestTags.EpisodeRow),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag(DetailsTestTags.episodeRow(episode.id)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(104.dp).height(64.dp).clip(RoundedCornerShape(6.dp))) {
                    EpisodeThumbnail(episode, series, Modifier.fillMaxSize())
                    episode.progressFraction()?.let { fraction ->
                        MediaProgressBar(
                            progress = fraction,
                            modifier = Modifier.fillMaxWidth().height(4.dp).align(Alignment.BottomCenter),
                        )
                    }
                }
                Column(
                    Modifier.weight(1f).padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        title,
                        modifier = Modifier.testTag(DetailsTestTags.EpisodeTitle),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metadata = listOfNotNull(
                        episode.durationMs?.takeIf { it > 0L }?.let { "${(it / 60_000).coerceAtLeast(1)} min" },
                        technicalInfoLabel,
                    ).joinToString(" · ")
                    val fillerBadge = episode.fillerBadgeLabel()
                    if (metadata.isNotBlank() || fillerBadge != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            fillerBadge?.let { DetailsChip(it, Modifier.testTag(DetailsTestTags.EpisodeFillerBadge)) }
                            if (metadata.isNotBlank()) {
                                Box(Modifier.weight(1f, fill = false).testTag(DetailsTestTags.EpisodeTechnicalInfo)) {
                                    Text(metadata,
                                        modifier = Modifier.testTag(DetailsTestTags.episodeTechnicalInfo(episode.id)),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    if (episode.plot.isNotBlank() && deviceClass != AppDeviceClass.Phone) {
                        Text(episode.plot, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    episode.progressLabel()?.let { progress ->
                        Text(progress, modifier = Modifier.testTag(DetailsTestTags.EpisodeProgress),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (watched) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Icon(
                    if (watched) Icons.Rounded.CheckCircle else Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = if (watched) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier.testTag(DetailsTestTags.episodeOptions(episode.id)),
            ) {
                Icon(Icons.Rounded.MoreVert, contentDescription = "Options for $title")
            }
            EpisodeActionsMenu(
                episode = episode,
                expanded = menuExpanded,
                onDismiss = { menuExpanded = false },
                onAbout = { aboutVisible = true },
                onMarkWatched = onMarkWatched,
                onMarkUnwatched = onMarkUnwatched,
            )
        }
    }
    if (aboutVisible) {
        EpisodeAboutDialog(
            episode = episode,
            title = title,
            onDismiss = { aboutVisible = false },
        )
    }
}

@Composable
internal fun EpisodeActionsMenu(
    episode: Episode,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onAbout: () -> Unit,
    onMarkWatched: () -> Unit,
    onMarkUnwatched: () -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    val cancelFocusRequester = remember { FocusRequester() }
    LaunchedEffect(expanded, deviceClass) {
        if (!expanded || !deviceClass.isTelevision) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { cancelFocusRequester.requestFocus() }.getOrDefault(false)) {
                return@LaunchedEffect
            }
        }
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier
            .consumeTvModalEscapingKeys(onBack = onDismiss)
            .testTag(DetailsTestTags.episodeActionsMenu(episode.id)),
    ) {
        if (deviceClass.isTelevision) {
            AppMenuItem(
                text = { Text("Cancel") },
                leadingIcon = { Icon(Icons.Rounded.Clear, contentDescription = null) },
                onClick = onDismiss,
                modifier = Modifier
                    .focusRequester(cancelFocusRequester)
                    .testTag(DetailsTestTags.episodeActionsCancel(episode.id)),
            )
        }
        AppMenuItem(
            text = { Text("About this episode") },
            leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
            onClick = {
                onDismiss()
                onAbout()
            },
            modifier = Modifier.testTag(DetailsTestTags.episodeAboutAction(episode.id)),
        )
        if (episode.isWatched()) {
            AppMenuItem(
                text = { Text("Mark unwatched") },
                leadingIcon = { Icon(Icons.Rounded.RemoveDone, contentDescription = null) },
                onClick = {
                    onDismiss()
                    onMarkUnwatched()
                },
                modifier = Modifier.testTag(DetailsTestTags.episodeMarkUnwatched(episode.id)),
            )
        } else {
            AppMenuItem(
                text = { Text("Mark watched") },
                leadingIcon = { Icon(Icons.Rounded.CheckCircle, contentDescription = null) },
                onClick = {
                    onDismiss()
                    onMarkWatched()
                },
                modifier = Modifier.testTag(DetailsTestTags.episodeMarkWatched(episode.id)),
            )
        }
    }
}

/**
 * Reads the complete episode title and synopsis, then its labelled facts ([episodeAboutFacts]),
 * without starting playback. On TV the text is one focus stop: Up/Down scroll it a step at a
 * time, then leave for Close; Back closes.
 */
@Composable
internal fun EpisodeAboutDialog(
    episode: Episode,
    title: String,
    onDismiss: () -> Unit,
) {
    val facts = remember(episode) { episode.episodeAboutFacts() }
    DetailsReadingDialog(
        title = "About this episode",
        dialogTag = DetailsTestTags.episodeAbout(episode.id),
        textTag = DetailsTestTags.episodeAboutText(episode.id),
        closeTag = DetailsTestTags.episodeAboutClose(episode.id),
        onDismiss = onDismiss,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            episode.plot.ifBlank { "No description is available for this episode." },
            style = MaterialTheme.typography.bodyLarge,
            color = if (episode.plot.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurface,
        )
        facts.forEach { (label, value) -> AboutFact(label, value) }
    }
}

/**
 * A reading dialog for complete Details text (an episode or the series). On TV the text is one
 * focus stop: Up/Down scroll it a step at a time, then leave for Close; Back closes.
 */
@Composable
internal fun DetailsReadingDialog(
    title: String,
    dialogTag: String,
    textTag: String,
    closeTag: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    // Dialog content has its own Android ComposeView; keep the caller's text scale and direction.
    val dialogDensity = LocalDensity.current
    val dialogLayoutDirection = LocalLayoutDirection.current
    val readingFocusRequester = remember { FocusRequester() }
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val scrollStep = with(LocalDensity.current) { 120.dp.toPx() }
    var readingFocused by remember { mutableStateOf(false) }
    var consumedScrollKey by remember { mutableStateOf<Key?>(null) }
    LaunchedEffect(television) {
        if (!television) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { readingFocusRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = if (television) MaterialTheme.colorScheme.surface else AlertDialogDefaults.containerColor,
        modifier = Modifier
            .consumeTvModalEscapingKeys(onBack = onDismiss)
            .testTag(dialogTag),
        title = {
            CompositionLocalProvider(LocalDensity provides dialogDensity, LocalLayoutDirection provides dialogLayoutDirection) {
                Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            CompositionLocalProvider(LocalDensity provides dialogDensity, LocalLayoutDirection provides dialogLayoutDirection) {
                Surface(
                    modifier = Modifier
                        .then(
                            if (television) {
                                Modifier
                                    .onFocusChanged { readingFocused = it.isFocused }
                                    .onPreviewKeyEvent { event ->
                                        val direction = when (event.key) {
                                            Key.DirectionDown -> 1
                                            Key.DirectionUp -> -1
                                            else -> return@onPreviewKeyEvent false
                                        }
                                        if (event.type == KeyEventType.KeyUp) {
                                            val consumed = consumedScrollKey == event.key
                                            consumedScrollKey = null
                                            consumed
                                        } else if ((direction > 0 && scrollState.canScrollForward) ||
                                            (direction < 0 && scrollState.canScrollBackward)
                                        ) {
                                            consumedScrollKey = event.key
                                            scope.launch { scrollState.scrollBy(direction * scrollStep) }
                                            true
                                        } else false
                                    }
                                    .focusRequester(readingFocusRequester)
                                    .focusable()
                            } else Modifier,
                        )
                        .semantics(mergeDescendants = true) { }
                        .testTag(textTag),
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Transparent,
                    border = if (television) {
                        BorderStroke(if (readingFocused) TelevisionFocusBorderWidth else 1.dp,
                            if (readingFocused) tvFocusRingColor()
                            else MaterialTheme.colorScheme.outline.copy(alpha = .5f))
                    } else null,
                ) {
                    Column(
                        Modifier
                            .focusProperties { canFocus = false }
                            .verticalScroll(scrollState)
                            .padding(if (television) 12.dp else 0.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        content = content,
                    )
                }
            }
        },
        confirmButton = {
            CompositionLocalProvider(LocalDensity provides dialogDensity, LocalLayoutDirection provides dialogLayoutDirection) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .then(if (television) Modifier.heightIn(min = 48.dp) else Modifier)
                        .televisionActionFocusOutline()
                        .testTag(closeTag),
                ) {
                    Text("Close")
                }
            }
        },
    )
}

/**
 * Movie Resume uses the series episode wording ("Resume · 42 min left") when both the checkpoint
 * and the duration are known. An unknown duration, live channel, a start only seconds in or a
 * near-end checkpoint keeps the plain label rather than inventing progress.
 */
internal fun MediaEntry.detailsPlayActionLabel(): String = when {
    resumePositionMs <= 0L -> "Play"
    isLive || (type != ContentType.MOVIE && type != ContentType.EPISODE) -> "Resume"
    !hasMeaningfulResumePosition() -> "Resume"
    else -> resumeProgressLabel(resumePositionMs, durationMs)
}

/** Under this much watched, Resume says nothing of progress: "Resume · 45 min left" after 5 s is noise. */
private const val RESUME_PROGRESS_WORDING_MIN_MS = 2 * 60_000L

/** "Resume · 42 min left", or plain "Resume" when the length is unknown or barely anything was watched. */
private fun resumeProgressLabel(positionMs: Long, durationMs: Long?): String {
    val duration = durationMs?.takeIf { it > 0L }
    if (duration == null || positionMs < RESUME_PROGRESS_WORDING_MIN_MS) return "Resume"
    return "Resume · ${timeLeftLabel(duration - positionMs)}"
}

/** "E5 · Title", or "Episode 5" when no provider or external title names the episode. */
internal fun Episode.rowTitle(seriesTitle: String? = null): String =
    episodeRowLabel(seasonNumber, episodeNumber, detailsTitle(seriesTitle))

internal fun Episode.isWatched(): Boolean = watchProgress?.let { it.completed && !it.removed } == true

internal fun Episode.hasMeaningfulResumePosition(): Boolean {
    val durableProgress = watchProgress?.takeUnless { it.removed }
    if (durableProgress?.completed == true) return false
    val position = durableProgress?.positionMs ?: resumePositionMs
    if (position <= 0L) return false
    val duration = durableProgress?.durationMs?.takeIf { it > 0L }
        ?: durationMs?.takeIf { it > 0L }
        ?: return true
    return position.toDouble() < duration.toDouble() * 0.92
}

internal fun Episode.progressFraction(): Float? {
    if (!hasMeaningfulResumePosition()) return null
    val durableProgress = watchProgress?.takeUnless { it.removed }
    val duration = durableProgress?.durationMs?.takeIf { it > 0L }
        ?: durationMs?.takeIf { it > 0L }
        ?: return null
    val position = durableProgress?.positionMs ?: resumePositionMs
    return (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
}

internal fun Episode.progressLabel(): String? {
    if (isWatched()) return "Watched"
    if (!hasMeaningfulResumePosition()) return null
    val durableProgress = watchProgress?.takeUnless { it.removed }
    val duration = durableProgress?.durationMs?.takeIf { it > 0L } ?: durationMs
    return resumeProgressLabel(durableProgress?.positionMs ?: resumePositionMs, duration)
}

/** "Resume S2 E5", "Play Special 3" for season 0, or "Play S2" when the episode has no number. */
internal fun Episode.primaryActionLabel(): String {
    val action = when {
        hasMeaningfulResumePosition() -> "Resume"
        isWatched() -> "Replay"
        else -> "Play"
    }
    val code = when {
        seasonNumber == 0 -> listOfNotNull("Special", episodeNumber.takeIf { it > 0 }?.toString())
        else -> listOfNotNull("S$seasonNumber".takeIf { seasonNumber > 0 }, "E$episodeNumber".takeIf { episodeNumber > 0 })
    }
    return (listOf(action) + code).joinToString(" ")
}

/**
 * The episode Resume or Play starts. With the series' Skip filler on ([skipFiller]), the next
 * episode after the latest completed one passes over skippable filler and recaps; a started one
 * still resumes, filler or not.
 */
internal fun SeriesDetails.preferredEpisode(skipFiller: Boolean = false): Episode? {
    val episodes = seasons.toSortedMap().values
        .flatten()
        .sortedWith(compareBy(Episode::seasonNumber).thenBy(Episode::episodeNumber).thenBy(Episode::id))
    // The saved activity may belong to a completed row absent from this partial cache. Its
    // verified target must not be replaced by an older resumable row while the full list loads.
    savedResumeTarget?.let { hint ->
        val target = episodes.singleOrNull { it.id == hint.mediaId && it.streamUrl.isNotBlank() &&
            it.watchProgress?.removed != true }
        // A canonical ACK can normalize this same event's future clock downward. Use that
        // rendered proof before comparing later events, rather than retaining the old clock.
        val activityPlayedAt = episodes.mapNotNull { episode ->
            episode.watchProgress?.takeIf { hint.activityEventId.isNotBlank() &&
                it.eventId == hint.activityEventId }?.playedAt
        }.minOrNull() ?: hint.activityPlayedAt
        val newerActivity = episodes.any { episode ->
            val progress = episode.watchProgress
            val event = progress?.eventId.orEmpty()
            if (hint.activityEventId.isNotBlank() && event == hint.activityEventId) return@any false
            val playedAt = episode.lastProgressAt()
            playedAt > activityPlayedAt ||
                (playedAt == activityPlayedAt && event.isNotBlank() &&
                    hint.activityEventId.isNotBlank() && event > hint.activityEventId)
        }
        if (target != null && !newerActivity) return target
    }
    val resumable = episodes
        .asSequence()
        .filter(Episode::hasMeaningfulResumePosition)
        .sortedWith(
            compareByDescending<Episode> { it.watchProgress?.playedAt ?: it.lastPlayedAt ?: Long.MIN_VALUE }
                .thenByDescending(Episode::seasonNumber)
                .thenByDescending(Episode::episodeNumber),
        )
        .firstOrNull()

    val latestCompleted = episodes
        .asSequence()
        .filter(Episode::isWatched)
        .maxWithOrNull(
            compareBy<Episode> { it.watchProgress?.playedAt ?: it.lastPlayedAt ?: Long.MIN_VALUE }
                .thenBy(Episode::seasonNumber)
                .thenBy(Episode::episodeNumber),
        )
    if (
        resumable != null &&
        (latestCompleted == null || resumable.lastProgressAt() >= latestCompleted.lastProgressAt())
    ) {
        return resumable
    }
    latestCompleted ?: return episodes.firstOrNull { !it.skippedByFillerSwitch(skipFiller) } ?: episodes.firstOrNull()
    val completedIndex = episodes.indexOfFirst { it.id == latestCompleted.id }
    return episodes
        .drop(completedIndex + 1)
        .firstOrNull { !it.isWatched() && !it.skippedByFillerSwitch(skipFiller) }
        ?: latestCompleted
}

private fun Episode.lastProgressAt(): Long = watchProgress?.playedAt ?: lastPlayedAt ?: Long.MIN_VALUE

internal fun SeriesDetails.seasonForEpisodeFocusKey(focusKey: String?): Int? {
    val episodeId = focusKey?.takeIf { it.startsWith("episode:") }?.removePrefix("episode:") ?: return null
    return seasons.entries.firstOrNull { (_, episodes) -> episodes.any { it.id == episodeId } }?.key
}

/** Labelled provider facts shown in the Details metadata card and the TV series About dialog. */
internal fun MediaEntry.detailsMetadataValues(): List<Pair<String, String>> = buildList {
    if (genre.isNotBlank()) add("Genre" to genre)
    if (cast.isNotBlank()) add("Cast" to cast)
    if (director.isNotBlank()) add("Director" to director)
    rating?.let { add("Rating" to String.format(Locale.US, "%.1f", it)) }
    durationMs?.let { add("Duration" to formatDuration(it)) }
    if (releaseDate.isNotBlank()) add("Released" to releaseDate)
}

@Composable
private fun MetadataBlock(entry: MediaEntry) {
    val values = entry.detailsMetadataValues()
    if (values.isEmpty()) return
    if (LocalAppDeviceClass.current.isTelevision) {
        TvDetailsReadingSection(
            title = "Details",
            containerColor = if (entry.isLive) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface,
            modifier = Modifier.testTag(DetailsTestTags.MetadataCard),
        ) {
            values.forEach { (label, value) ->
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(label, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        return
    }
    OutlinedCard(Modifier.fillMaxWidth().testTag(DetailsTestTags.MetadataCard)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            values.forEach { (label, value) ->
                Row(Modifier.fillMaxWidth()) {
                    Text(label, Modifier.width(100.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        value,
                        Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** A remote focus target that exposes complete text without scrolling past unread content. */
@Composable
private fun TvDetailsReadingSection(
    title: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable () -> Unit,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val scrollStep = with(LocalDensity.current) { 120.dp.toPx() }
    var focused by remember { mutableStateOf(false) }
    var consumedScrollKey by remember { mutableStateOf<Key?>(null) }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { event ->
                val direction = when (event.key) {
                    Key.DirectionDown -> 1
                    Key.DirectionUp -> -1
                    else -> return@onPreviewKeyEvent false
                }
                if (event.type == KeyEventType.KeyUp) {
                    val consumed = consumedScrollKey == event.key
                    consumedScrollKey = null
                    consumed
                } else if ((direction > 0 && scrollState.canScrollForward) ||
                    (direction < 0 && scrollState.canScrollBackward)
                ) {
                    consumedScrollKey = event.key
                    scope.launch { scrollState.scrollBy(direction * scrollStep) }
                    true
                } else false
            }
            .semantics(mergeDescendants = true) { }
            .focusable(),
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        border = BorderStroke(if (focused) TelevisionFocusBorderWidth else 1.dp,
            if (focused) tvFocusRingColor() else MaterialTheme.colorScheme.outline.copy(alpha = .5f)),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 260.dp)
                .focusProperties { canFocus = false }.verticalScroll(scrollState).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

/**
 * The day chips above a live channel's schedule. On TV a focused chip shows its day, like a tab,
 * and Down (or OK) moves into that day's programmes; on touch a tap selects.
 */
@Composable
private fun ScheduleDayChips(
    days: List<DetailsScheduleDay>,
    displayedDayStart: Long?,
    todayStart: Long,
    listState: LazyListState,
    selectedRequester: FocusRequester,
    onSelect: (Long) -> Unit,
    /** Moves focus to the shown day's entry row; false when it lists nothing to focus. */
    onEnterList: () -> Boolean,
) {
    val deviceClass = LocalAppDeviceClass.current
    val television = deviceClass.isTelevision
    val rowPadding = detailsFocusRowHorizontalPadding(deviceClass)
    LazyRow(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .focusProperties {
                // Arriving from above or from the list lands on the shown day, not the nearest
                // chip: focusing another chip would switch the day under the viewer.
                onEnter = {
                    if (requestedFocusDirection != FocusDirection.Enter) {
                        runCatching { selectedRequester.requestFocus() }
                    }
                }
            }
            .focusGroup()
            .onPreviewKeyEvent { event ->
                // The programme on air can be far down today's list; a plain focus search would
                // stop at the first row. Compose the target row first, then focus it.
                television && event.key == Key.DirectionDown && event.type == KeyEventType.KeyDown && onEnterList()
            }
            .horizontalScrollEdgeFade(listState, rowPadding)
            .testTag(DetailsTestTags.ScheduleDays),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(horizontal = rowPadding, vertical = 6.dp),
    ) {
        lazyItems(days, key = DetailsScheduleDay::startAt, contentType = { "details-schedule-day" }) { day ->
            val selected = day.startAt == displayedDayStart
            val dayLabel = remember(day.startAt, todayStart) { scheduleDayLabel(day.startAt, todayStart) }
            FilterChip(
                selected = selected,
                onClick = {
                    onSelect(day.startAt)
                    if (television) onEnterList()
                },
                label = {
                    Text(
                        dayLabel,
                        fontWeight = if (selected) FontWeight.SemiBold else null,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                shape = if (television) RoundedCornerShape(8.dp) else FilterChipDefaults.shape,
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .then(if (selected) Modifier.focusRequester(selectedRequester) else Modifier)
                    .onFocusChanged { focus ->
                        if (television && focus.isFocused) onSelect(day.startAt)
                    }
                    .then(
                        if (television) {
                            Modifier.heightIn(min = 40.dp).televisionActionFocusOutline(radius = 8.dp)
                        } else {
                            Modifier
                        },
                    )
                    .testTag(DetailsTestTags.scheduleDay(day.startAt)),
            )
        }
    }
}

/**
 * One programme of a live channel's schedule: start time and length, title and synopsis, and
 * what OK does now. Live plays the channel, catch-up replays from the start, upcoming records.
 */
@Composable
private fun ProgrammeRow(
    entry: MediaEntry,
    program: Program,
    now: Long,
    navigator: DetailsLazyFocusNavigator,
    onRecordProgram: (Program) -> Unit,
    onPlayProgram: (Program?) -> Unit,
    /** A short explanation when the programme can no longer be watched. */
    onUnavailable: (String) -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    val television = deviceClass.isTelevision
    val availability = entry.programmeAvailability(program, now)
    val rowFocusRequester = remember(program.id) { FocusRequester() }
    DisposableEffect(program.id, navigator) {
        navigator.registerRow(program.id, rowFocusRequester)
        onDispose { navigator.unregisterRow(program.id, rowFocusRequester) }
    }
    FocusSurface(
        onClick = {
            // The row may have been drawn up to a clock tick ago; act on the moment of the press.
            val at = System.currentTimeMillis()
            when (entry.programmeAvailability(program, at)) {
                ProgrammeAvailability.Live -> onPlayProgram(null)
                ProgrammeAvailability.CatchUp -> onPlayProgram(program)
                ProgrammeAvailability.Upcoming -> onRecordProgram(program)
                ProgrammeAvailability.Missed -> onUnavailable(entry.missedProgrammeMessage(at))
            }
        },
        selected = availability == ProgrammeAvailability.Live,
        modifier = Modifier
            .focusRequester(rowFocusRequester)
            .browseJourneyFocusTarget("program:${program.id}")
            .padding(horizontal = detailsFocusRowHorizontalPadding(deviceClass))
            .fillMaxWidth()
            .heightIn(min = 76.dp)
            .semantics {
                stateDescription = when (availability) {
                    ProgrammeAvailability.Live -> "On now. Play live"
                    ProgrammeAvailability.CatchUp -> "Replay from the start"
                    ProgrammeAvailability.Missed -> "Not available to replay"
                    ProgrammeAvailability.Upcoming -> "Record"
                }
            }
            .testTag(DetailsTestTags.scheduleProgramme(program.id)),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                // A programme that can no longer be watched stays readable but steps back.
                .alpha(if (availability == ProgrammeAvailability.Missed) .5f else 1f)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (television) 18.dp else 14.dp),
        ) {
            Column(Modifier.widthIn(min = if (television) 72.dp else 60.dp)) {
                Text(
                    formatTime(program.startAt),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    scheduleDurationLabel(program.endAt - program.startAt),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    program.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (program.description.isNotBlank()) {
                    Text(
                        program.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (availability == ProgrammeAvailability.Live) {
                    MediaProgressBar(
                        progress = program.progress(now),
                        modifier = Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp),
                        // A phone in light mode draws this row light, where a white track would vanish.
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                }
            }
            ProgrammeRowStatus(availability)
        }
    }
}

/** The trailing status of a schedule row, naming what OK does. */
@Composable
private fun ProgrammeRowStatus(availability: ProgrammeAvailability) {
    val colors = MaterialTheme.colorScheme
    when (availability) {
        ProgrammeAvailability.Live -> LiveBadge(Modifier.testTag(DetailsTestTags.ScheduleLiveBadge))
        ProgrammeAvailability.CatchUp -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Rounded.Replay, null, Modifier.size(20.dp), tint = colors.primary)
            Text(
                "Watch",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = colors.primary,
                maxLines = 1,
            )
        }
        ProgrammeAvailability.Missed -> Text(
            "Not available",
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            maxLines = 1,
        )
        ProgrammeAvailability.Upcoming -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Rounded.Schedule, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            Text(
                "Record",
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun RecordingsScreen(recordings: List<Recording>, viewModel: AppViewModel) {
    // Recordings intentionally remains a task/status list: each row exposes Play or Cancel and a
    // destructive-action confirmation, rather than one catalog-item action and stable artwork.
    // Adapting it to the browse carousel would hide those semantics instead of sharing geometry.
    val deviceClass = LocalAppDeviceClass.current
    val listState = rememberLazyListState()
    val firstFocusRequester = remember { FocusRequester() }
    UtilityContentEntryFocusEffect(listState, firstFocusRequester,
        recordings.firstOrNull()?.id ?: "empty-recordings", recordings.isNotEmpty())
    Column(Modifier.fillMaxSize()) {
        SectionTitle("Recordings", "Scheduled and saved programmes")
        if (recordings.isEmpty()) {
            ContentFocusEmptyState("No recordings", "Schedule a programme from the guide or record a live channel.",
                Modifier.fillMaxSize().focusRequester(firstFocusRequester))
            return
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = utilityScreenHorizontalPadding(deviceClass),
                end = utilityScreenHorizontalPadding(deviceClass),
                bottom = 36.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            lazyItemsIndexed(recordings, key = { _, recording -> recording.id }, contentType = { _, _ -> "recording" }) { index, recording ->
                RecordingCard(
                    recording = recording,
                    onPlay = { viewModel.playRecording(recording) },
                    onCancel = { viewModel.cancelRecording(recording) },
                    initialFocusTarget = index == 0,
                    contentFocusRequester = firstFocusRequester.takeIf { index == 0 },
                )
            }
        }
    }
}

@Composable
internal fun RecordingCard(
    recording: Recording,
    onPlay: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    initialFocusTarget: Boolean = false,
    contentFocusRequester: FocusRequester? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val playable = recording.status == RecordingStatus.COMPLETED || recording.status == RecordingStatus.PARTIAL
    val cancellable = recording.status == RecordingStatus.SCHEDULED || recording.status == RecordingStatus.RECORDING
    var confirmCancel by remember { mutableStateOf(false) }

    @Composable
    fun Content() {
        if (deviceClass == AppDeviceClass.Phone) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RecordingCardBody(recording, Modifier.fillMaxWidth())
                RecordingCardActions(
                    playable = playable,
                    cancellable = cancellable,
                    onPlay = onPlay,
                    onCancel = { confirmCancel = true },
                    modifier = Modifier.fillMaxWidth(),
                    alignTrailing = true,
                    initialFocusTarget = initialFocusTarget && cancellable,
                    contentFocusRequester = contentFocusRequester,
                )
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RecordingCardBody(recording, Modifier.weight(1f))
                RecordingCardActions(
                    playable = playable,
                    cancellable = cancellable,
                    onPlay = onPlay,
                    onCancel = { confirmCancel = true },
                    modifier = Modifier.padding(start = 12.dp).focusGroup(),
                    initialFocusTarget = initialFocusTarget && cancellable,
                    contentFocusRequester = contentFocusRequester,
                )
            }
        }
    }

    val cardModifier = modifier
        .fillMaxWidth()
        .contentFocusTarget(initialFocusTarget && !cancellable, targetRequester = contentFocusRequester)
        .then(
            if (!playable && !cancellable) Modifier.focusable(deviceClass.usesSideNavigation) else Modifier,
        )
    if (playable) {
        ElevatedCard(onClick = onPlay, modifier = cardModifier) { Content() }
    } else {
        ElevatedCard(modifier = cardModifier) { Content() }
    }
    if (confirmCancel) {
        RecordingCancelDialog(
            recording = recording,
            onConfirm = {
                confirmCancel = false
                onCancel()
            },
            onDismiss = { confirmCancel = false },
        )
    }
}

@Composable
private fun RecordingCardBody(recording: Recording, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = RoundedCornerShape(12.dp), color = recording.status.statusColor().copy(alpha = .16f)) {
            Icon(recording.status.statusIcon(), null, Modifier.padding(12.dp), tint = recording.status.statusColor())
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(
                recording.title,
                modifier = Modifier.testTag(RecordingCardTestTags.Title),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${recording.status.displayName()} · ${formatDateTime(recording.startAt)}",
                modifier = Modifier.testTag(RecordingCardTestTags.Status),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (recording.bytesWritten > 0) Text(formatBytes(recording.bytesWritten), style = MaterialTheme.typography.labelMedium)
            if (recording.error.isNotBlank()) {
                Text(
                    HttpClient.redact(recording.error),
                    color = if (recording.status == RecordingStatus.PARTIAL) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (recording.status == RecordingStatus.RECORDING || recording.status == RecordingStatus.FINALIZING) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }
    }
}

@Composable
private fun RecordingCardActions(
    playable: Boolean,
    cancellable: Boolean,
    onPlay: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    alignTrailing: Boolean = false,
    initialFocusTarget: Boolean = false,
    contentFocusRequester: FocusRequester? = null,
) {
    Row(
        modifier,
        horizontalArrangement = if (alignTrailing) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            cancellable -> {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .televisionActionFocusOutline()
                        .contentFocusTarget(initialFocusTarget, targetRequester = contentFocusRequester)
                        .testTag(RecordingCardTestTags.CancelAction),
                ) {
                    Icon(Icons.Rounded.Stop, "Cancel recording")
                }
            }
            playable -> {
                IconButton(onClick = onPlay, modifier = Modifier.testTag(RecordingCardTestTags.PlayAction)) {
                    Icon(Icons.Rounded.PlayArrow, "Play recording")
                }
            }
        }
    }
}

@Composable
private fun RecordingCancelDialog(
    recording: Recording,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val dismissFocusRequester = remember { FocusRequester() }
    RouteModalActiveEffect()
    LaunchedEffect(Unit) {
        runCatching { dismissFocusRequester.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier
            .consumeTvModalEscapingKeys(onBack = onDismiss)
            .testTag(RecordingCardTestTags.CancelDialog),
        title = { Text("Cancel recording?") },
        text = { Text("Stop recording ${recording.title} and mark it as cancelled.") },
        confirmButton = {
            TextButton(onClick = onConfirm,
                modifier = Modifier.televisionActionFocusOutline().testTag(RecordingCardTestTags.CancelConfirm)) {
                Text("Cancel recording", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .televisionActionFocusOutline()
                    .focusRequester(dismissFocusRequester)
                    .testTag(RecordingCardTestTags.CancelDismiss),
            ) {
                Text("Keep")
            }
        },
    )
}

@Composable
fun ProvidersScreen(providers: List<ProviderProfile>, viewModel: AppViewModel) {
    ProvidersContent(
        providers = providers,
        onAddProvider = { viewModel.openProviderEditor() },
        onSyncProvider = { provider -> viewModel.syncProvider(provider.id) },
        onEditProvider = { provider -> viewModel.openProviderEditor(provider.id) },
        onDeleteProvider = { provider -> viewModel.deleteProvider(provider.id) },
    )
}

@Composable
internal fun ProvidersContent(
    providers: List<ProviderProfile>,
    onAddProvider: () -> Unit,
    onSyncProvider: (ProviderProfile) -> Unit,
    onEditProvider: (ProviderProfile) -> Unit,
    onDeleteProvider: (ProviderProfile) -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    val firstProviderId = providers.firstOrNull()?.id
    val listState = rememberLazyListState()
    val firstFocusRequester = remember { FocusRequester() }
    UtilityContentEntryFocusEffect(listState, firstFocusRequester,
        firstProviderId ?: "add-provider", providers.isNotEmpty())
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = utilityScreenHorizontalPadding(deviceClass)),
    ) {
        ContextScreenDescription("Manage your IPTV and media services") {
            Button(
                onClick = onAddProvider,
                modifier = Modifier
                    .contentFocusTarget(providers.isEmpty(), targetRequester = firstFocusRequester)
                    .testTag(ProvidersScreenTestTags.AddProvider),
            ) {
                Icon(Icons.Rounded.Add, null)
                Text("Add provider", Modifier.padding(start = 8.dp))
            }
        }
        if (providers.isEmpty()) {
            EmptyState("No providers", "Connect an existing IPTV or Jellyfin subscription.", Modifier.fillMaxSize())
            return
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            lazyItems(providers, key = ProviderProfile::id, contentType = { "provider" }) { provider ->
                ProviderCard(
                    provider = provider,
                    onSync = { onSyncProvider(provider) },
                    onEdit = { onEditProvider(provider) },
                    onDelete = { onDeleteProvider(provider) },
                    focusOnContentRequest = provider.id == firstProviderId,
                    contentFocusRequester = firstFocusRequester.takeIf { provider.id == firstProviderId },
                )
            }
        }
    }
}

@Composable
internal fun ProviderCard(
    provider: ProviderProfile,
    onSync: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    focusOnContentRequest: Boolean = false,
    contentFocusRequester: FocusRequester? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val status = providerSyncStatus(provider)
    var confirmDelete by remember { mutableStateOf(false) }
    OutlinedCard(modifier.fillMaxWidth()) {
        if (deviceClass == AppDeviceClass.Phone) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ProviderCardHeader(
                    provider = provider,
                    status = status,
                    onEdit = onEdit,
                    modifier = Modifier.fillMaxWidth(),
                    focusOnContentRequest = focusOnContentRequest,
                    contentFocusRequester = contentFocusRequester,
                )
                ProviderCardActions(
                    onSync = onSync,
                    onEdit = onEdit,
                    onDelete = { confirmDelete = true },
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    alignTrailing = true,
                )
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProviderCardHeader(
                    provider = provider,
                    status = status,
                    onEdit = onEdit,
                    modifier = Modifier.weight(1f),
                    focusOnContentRequest = focusOnContentRequest,
                    contentFocusRequester = contentFocusRequester,
                )
                ProviderCardActions(
                    onSync = onSync,
                    onEdit = onEdit,
                    onDelete = { confirmDelete = true },
                    modifier = Modifier.padding(start = 14.dp).focusGroup(),
                )
            }
        }
    }
    if (confirmDelete) {
        ProviderDeleteDialog(
            provider = provider,
            onConfirm = {
                confirmDelete = false
                onDelete()
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun ProviderCardHeader(
    provider: ProviderProfile,
    status: String,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
    focusOnContentRequest: Boolean = false,
    contentFocusRequester: FocusRequester? = null,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer) {
            Icon(provider.type.icon(), null, Modifier.padding(14.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    provider.name,
                    modifier = Modifier.weight(1f).testTag(ProviderCardTestTags.Name),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                AssistChip(
                    onClick = onEdit,
                    modifier = Modifier
                        .televisionActionFocusOutline(8.dp)
                        .contentFocusTarget(focusOnContentRequest, targetRequester = contentFocusRequester)
                        .testTag(ProviderCardTestTags.TypeChip),
                    label = { Text(provider.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
            Text(
                HttpClient.redact(provider.serverUrl.ifBlank { provider.playlistUrl }).ifBlank { "No URL saved" },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                status,
                modifier = Modifier.testTag(ProviderCardTestTags.Status),
                color = if (provider.lastSyncError == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ProviderCardActions(
    onSync: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    alignTrailing: Boolean = false,
) {
    Row(
        modifier.testTag(ProviderCardTestTags.ActionsRow),
        horizontalArrangement = if (alignTrailing) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onSync,
            modifier = Modifier.televisionActionFocusOutline().testTag(ProviderCardTestTags.SyncAction)) {
            Icon(Icons.Rounded.Refresh, "Sync")
        }
        IconButton(onClick = onEdit,
            modifier = Modifier.televisionActionFocusOutline().testTag(ProviderCardTestTags.EditAction)) {
            Icon(Icons.Rounded.Edit, "Edit")
        }
        IconButton(onClick = onDelete,
            modifier = Modifier.televisionActionFocusOutline().testTag(ProviderCardTestTags.DeleteAction)) {
            Icon(Icons.Rounded.Delete, "Delete")
        }
    }
}

private fun providerSyncStatus(provider: ProviderProfile): String =
    when {
        !provider.enabled -> "Disabled"
        provider.lastSyncError != null -> providerSyncFailureText(provider.lastSyncError)
        provider.lastSyncAt != null -> "Synced ${formatDateTime(provider.lastSyncAt)}"
        else -> "Not synchronized yet"
    }

@Composable
private fun ProviderDeleteDialog(
    provider: ProviderProfile,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val dismissFocusRequester = remember { FocusRequester() }
    RouteModalActiveEffect()
    LaunchedEffect(Unit) {
        runCatching { dismissFocusRequester.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier
            .consumeTvModalEscapingKeys(onBack = onDismiss)
            .testTag(ProviderCardTestTags.DeleteDialog),
        title = { Text("Delete provider?") },
        text = {
            Text(
                "Remove ${provider.name} and its synced channels, movies, series, and guide data from this device.",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm,
                modifier = Modifier.televisionActionFocusOutline().testTag(ProviderCardTestTags.DeleteConfirm)) {
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .televisionActionFocusOutline()
                    .focusRequester(dismissFocusRequester)
                    .testTag(ProviderCardTestTags.DeleteCancel),
            ) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun ProviderEditorScreen(state: ProviderEditorState, viewModel: AppViewModel) {
    val deviceClass = LocalAppDeviceClass.current
    if (state.loading) {
        ContentFocusLoadingPane("Loading provider settings")
        return
    }
    if (state.error != null && state.profile == null) {
        ContentFocusEmptyState(
            "Provider settings unavailable",
            state.error,
            Modifier.fillMaxSize(),
        ) { focusModifier ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = viewModel::retryProviderEditor, modifier = focusModifier) {
                    Text("Retry")
                }
                if (shouldShowSoftBackAffordance(canGoBack = true, deviceClass)) {
                    TextButton(onClick = viewModel::back) {
                        Text("Back")
                    }
                }
            }
        }
        return
    }
    ProviderEditorForm(
        state = state,
        onSaveProvider = viewModel::saveProvider,
        onCancel = viewModel::back,
        onStopCheck = viewModel::stopProviderCheck,
    )
}

@Composable
internal fun ProviderEditorForm(
    state: ProviderEditorState,
    onSaveProvider: (ProviderProfile, ProviderSecrets) -> Unit,
    onCancel: () -> Unit,
    /** Cancel or Back while the connection is being checked stops the check and keeps the form. */
    onStopCheck: () -> Unit = {},
) {
    val context = LocalContext.current
    val deviceClass = LocalAppDeviceClass.current
    key(state.profile?.id) {
        val original = state.profile
        var name by rememberSaveable { mutableStateOf(original?.name.orEmpty()) }
        var type by rememberSaveable { mutableStateOf(original?.type ?: ProviderType.XTREAM) }
        var serverUrl by rememberSaveable { mutableStateOf(original?.serverUrl.orEmpty()) }
        var playlistUrl by rememberSaveable { mutableStateOf(original?.playlistUrl.orEmpty()) }
        var epgDraft by rememberSaveable(stateSaver = ProviderEpgDraft.Saver) {
            mutableStateOf(ProviderEpgDraft(original?.epgUrl.orEmpty()))
        }
        val epgUrl = epgDraft.value
        var username by rememberSaveable { mutableStateOf(state.secrets.username) }
        var password by rememberSaveable { mutableStateOf(state.secrets.password) }
        var accessToken by rememberSaveable { mutableStateOf(state.secrets.accessToken) }
        var userId by rememberSaveable { mutableStateOf(state.secrets.userId) }
        var macAddress by rememberSaveable { mutableStateOf(original?.macAddress.orEmpty()) }
        var userAgent by rememberSaveable {
            mutableStateOf(original?.userAgent ?: ProviderProfile.DEFAULT_USER_AGENT)
        }
        var headers by rememberSaveable {
            mutableStateOf(state.secrets.customHeaders.entries.joinToString("\n") { "${it.key}: ${it.value}" })
        }
        var syncHours by rememberSaveable { mutableIntStateOf(original?.syncIntervalHours ?: 6) }
        var enabled by rememberSaveable { mutableStateOf(original?.enabled ?: true) }
        var quickSetupUrl by rememberSaveable { mutableStateOf("") }
        val quickSetupFirst = deviceClass.isTelevision && original == null
        var manualSetupExpanded by rememberSaveable { mutableStateOf(!quickSetupFirst) }
        var quickSetupHiddenAfterImport by rememberSaveable { mutableStateOf(false) }
        var activeTvFieldKey by remember { mutableStateOf<String?>(null) }
        var focusSaveWhenRequiredReady by remember { mutableStateOf(false) }
        var focusManualFirstWhenExpanded by remember { mutableStateOf(false) }
        var localError by rememberSaveable { mutableStateOf<String?>(null) }
        var discardConfirmationVisible by rememberSaveable { mutableStateOf(false) }
        val saveFocusRequester = remember { FocusRequester() }
        val manualFirstFocusRequester = remember { FocusRequester() }
        val tvFieldEditorController = remember(activeTvFieldKey) {
            TvFieldEditorController(
                activeFieldKey = activeTvFieldKey,
                openField = { activeTvFieldKey = it },
                closeField = { activeTvFieldKey = null },
            )
        }
        var advancedExpanded by rememberSaveable {
            mutableStateOf(
                original != null ||
                    name.isNotBlank() ||
                    epgUrl.isNotBlank() ||
                    accessToken.isNotBlank() ||
                    userId.isNotBlank() ||
                    headers.isNotBlank() ||
                    userAgent != ProviderProfile.DEFAULT_USER_AGENT ||
                    syncHours != 6 ||
                    !enabled,
            )
        }
        val showAdvancedFields = advancedExpanded
        val showManualSetupFields = !quickSetupFirst || manualSetupExpanded
        fun applyDerivedEpgUrl(value: String) {
            epgDraft = epgDraft.applyDerived(value)
        }
        fun clearDerivedEpgUrl() {
            epgDraft = epgDraft.clearDerived()
        }
        fun focusSaveWhenRequiredFieldsReady() {
            if (deviceClass.usesSideNavigation) focusSaveWhenRequiredReady = true
        }
        fun applyRequiredInput(update: () -> Unit) {
            localError = null
            update()
            focusSaveWhenRequiredFieldsReady()
        }
        fun applyUserEpgUrl(value: String) {
            epgDraft = epgDraft.applyUser(value)
        }
        fun applyXtreamServerInput(value: String) {
            val hint = ProviderUrlParser.parse(value)
            if (hint?.type == ProviderType.XTREAM) {
                serverUrl = hint.serverUrl
                username = hint.username
                password = hint.password
                applyDerivedEpgUrl(hint.epgUrl)
                if (name.isBlank()) name = defaultProviderName(ProviderType.XTREAM)
            } else {
                serverUrl = value
            }
        }
        fun xtreamServerInputCompletesCredentials(value: String): Boolean {
            val hint = ProviderUrlParser.parse(value)
            return hint?.type == ProviderType.XTREAM && hint.username.isNotBlank() && hint.password.isNotBlank()
        }
        fun applyM3uPlaylistInput(value: String) {
            val hint = ProviderUrlParser.parse(value)
            playlistUrl = hint?.playlistUrl?.ifBlank { value.trim() } ?: value
            if (hint?.type == ProviderType.XTREAM) {
                applyDerivedEpgUrl(hint.epgUrl)
            } else {
                clearDerivedEpgUrl()
            }
            if (name.isBlank()) name = defaultProviderName(ProviderType.M3U)
        }
        fun applyQuickSetupInput(value: String, hideOnSuccess: Boolean = false) {
            localError = null
            quickSetupUrl = value
            val hint = ProviderUrlParser.parse(value)
            if (hint == null) {
                quickSetupHiddenAfterImport = false
                if (quickSetupFirst && value.isNotBlank()) {
                    manualSetupExpanded = true
                    focusManualFirstWhenExpanded = true
                    localError = "Provider URL not recognized"
                }
                return
            }
            manualSetupExpanded = true
            when (hint.type) {
                ProviderType.XTREAM -> {
                    if (type == ProviderType.M3U && hint.playlistUrl.isNotBlank()) {
                        playlistUrl = hint.playlistUrl
                        serverUrl = ""
                        macAddress = ""
                        accessToken = ""
                        userId = ""
                        username = ""
                        password = ""
                        applyDerivedEpgUrl(hint.epgUrl)
                        focusSaveWhenRequiredFieldsReady()
                        if (name.isBlank()) name = defaultProviderName(ProviderType.M3U)
                    } else {
                        type = ProviderType.XTREAM
                        serverUrl = hint.serverUrl
                        playlistUrl = ""
                        macAddress = ""
                        accessToken = ""
                        userId = ""
                        username = hint.username
                        password = hint.password
                        applyDerivedEpgUrl(hint.epgUrl)
                        focusSaveWhenRequiredFieldsReady()
                        if (name.isBlank()) name = defaultProviderName(ProviderType.XTREAM)
                    }
                }
                ProviderType.M3U -> {
                    type = ProviderType.M3U
                    playlistUrl = hint.playlistUrl
                    serverUrl = ""
                    macAddress = ""
                    accessToken = ""
                    userId = ""
                    username = ""
                    password = ""
                    clearDerivedEpgUrl()
                    focusSaveWhenRequiredFieldsReady()
                    if (name.isBlank()) name = defaultProviderName(ProviderType.M3U)
                }
                else -> Unit
            }
            quickSetupHiddenAfterImport = hideOnSuccess && providerRequiredFieldsReady(
                type,
                serverUrl,
                playlistUrl,
                username,
                password,
                macAddress,
                accessToken,
                userId,
            )
            quickSetupUrl = ""
        }
        fun applyProviderTypeChange(value: ProviderType) {
            if (value == type) return
            localError = null
            type = value
            quickSetupUrl = ""
            quickSetupHiddenAfterImport = false
            activeTvFieldKey = null
            focusSaveWhenRequiredReady = false
            if (deviceClass.isTelevision) {
                focusManualFirstWhenExpanded = true
            }
            serverUrl = ""
            playlistUrl = ""
            epgDraft = ProviderEpgDraft()
            username = ""
            password = ""
            macAddress = ""
            accessToken = ""
            userId = ""
            if (name.isBlank()) name = defaultProviderName(value)
        }
        val requiredFieldsReady = providerRequiredFieldsReady(type, serverUrl, playlistUrl, username, password, macAddress, accessToken, userId)
        val initialHeaders = state.secrets.customHeaders.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        val hasUnsavedChanges =
            name != original?.name.orEmpty() ||
                type != (original?.type ?: ProviderType.XTREAM) ||
                serverUrl != original?.serverUrl.orEmpty() ||
                playlistUrl != original?.playlistUrl.orEmpty() ||
                epgUrl != original?.epgUrl.orEmpty() ||
                username != state.secrets.username ||
                password != state.secrets.password ||
                accessToken != state.secrets.accessToken ||
                userId != state.secrets.userId ||
                macAddress != original?.macAddress.orEmpty() ||
                userAgent != (original?.userAgent ?: ProviderProfile.DEFAULT_USER_AGENT) ||
                headers != initialHeaders ||
                syncHours != (original?.syncIntervalHours ?: 6) ||
                enabled != (original?.enabled ?: true) ||
                quickSetupUrl.isNotEmpty()
        fun requestCancel() {
            if (state.saving) {
                onStopCheck()
                return
            }
            if (hasUnsavedChanges) {
                discardConfirmationVisible = true
            } else {
                onCancel()
            }
        }
        BackHandler {
            requestCancel()
        }
        val showQuickSetupControls = original == null && !(quickSetupHiddenAfterImport && requiredFieldsReady)
        LaunchedEffect(focusSaveWhenRequiredReady, requiredFieldsReady) {
            if (focusSaveWhenRequiredReady && requiredFieldsReady) {
                withFrameNanos { }
                withFrameNanos { }
                runCatching { saveFocusRequester.requestFocus() }
                focusSaveWhenRequiredReady = false
            }
        }
        LaunchedEffect(focusManualFirstWhenExpanded, showManualSetupFields, type) {
            if (focusManualFirstWhenExpanded && showManualSetupFields) {
                withFrameNanos { }
                withFrameNanos { }
                runCatching { manualFirstFocusRequester.requestFocus() }
                focusManualFirstWhenExpanded = false
            }
        }
        val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                localError = null
                runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                playlistUrl = uri.toString()
                clearDerivedEpgUrl()
                focusSaveWhenRequiredFieldsReady()
                if (name.isBlank()) name = "Local playlist"
            }
        }
        fun saveProvider() {
            val resolvedName = name.trim().ifBlank { defaultProviderName(type) }
            val profile = sanitizedProviderProfile(
                original = original,
                type = type,
                name = resolvedName,
                serverUrl = serverUrl,
                playlistUrl = playlistUrl,
                epgUrl = epgUrl,
                userAgent = userAgent,
                macAddress = macAddress,
                enabled = enabled,
                syncHours = syncHours,
            )
            onSaveProvider(
                profile,
                sanitizedProviderSecrets(
                    type = type,
                    username = username,
                    password = password,
                    accessToken = accessToken,
                    userId = userId,
                    headers = headers,
                ),
            )
        }
        val quickSetupContentFocus = quickSetupFirst && !manualSetupExpanded
        val typeSelectorContentFocus = original != null
        val saveContentFocus = quickSetupFirst && showManualSetupFields && requiredFieldsReady
        val manualFirstContentFocus = quickSetupFirst && showManualSetupFields && !saveContentFocus

        CompositionLocalProvider(LocalTvFieldEditorController provides tvFieldEditorController) {
            Column(
                Modifier
                    .fillMaxSize()
                    .then(if (deviceClass.isTelevision) Modifier.consumeTvModalEscapingKeys() else Modifier)
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = utilityScreenHorizontalPadding(deviceClass),
                        end = utilityScreenHorizontalPadding(deviceClass),
                        bottom = 48.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ContextScreenDescription(
                    "Use only services and playlists you are authorized to access",
                    compact = deviceClass.isTelevision,
                )
                if (showQuickSetupControls) {
                    val clipboardText = rememberClipboardText()
                    val clipboardProviderHint = remember(clipboardText) { ProviderUrlParser.parse(clipboardText) }
                    val quickSetupPasteAvailable = clipboardProviderHint != null && !requiredFieldsReady
                    if (deviceClass.isTelevision) {
                        ProviderQuickSetupControls(
                            value = quickSetupUrl,
                            onValueChange = { applyQuickSetupInput(it, hideOnSuccess = true) },
                            pasteEnabled = quickSetupPasteAvailable,
                            onPasteClipboard = { applyQuickSetupInput(clipboardText, hideOnSuccess = true) },
                            modifier = Modifier.fillMaxWidth(),
                            focusOnContentRequest = quickSetupContentFocus,
                            focusPasteOnContentRequest = quickSetupContentFocus && quickSetupPasteAvailable,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ProviderField(
                                value = quickSetupUrl,
                                onValueChange = { value ->
                                    localError = null
                                    quickSetupHiddenAfterImport = false
                                    quickSetupUrl = value
                                },
                                label = "Auto-fill URL",
                                placeholder = "Xtream get.php/player_api.php or M3U URL",
                                modifier = Modifier.fillMaxWidth().contentFocusTarget(),
                                keyboardType = KeyboardType.Uri,
                                onImeAction = { applyQuickSetupInput(it) },
                            )
                            if (quickSetupPasteAvailable) {
                                FilledTonalButton(
                                    onClick = { applyQuickSetupInput(clipboardText, hideOnSuccess = true) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag(ProviderEditorTestTags.QuickSetupPasteAction),
                                ) {
                                    Icon(Icons.Rounded.ContentPaste, null, Modifier.size(20.dp))
                                    Text(
                                        "Paste URL",
                                        Modifier.padding(start = 8.dp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
                if (quickSetupFirst && !manualSetupExpanded) {
                    ProviderEditorManualSetupButton(
                        onClick = {
                            manualSetupExpanded = true
                            focusManualFirstWhenExpanded = true
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    )
                }

                if (showManualSetupFields) {
                    ProviderTypeSelector(type, ::applyProviderTypeChange, focusOnContentRequest = typeSelectorContentFocus)

                    when (type) {
                        ProviderType.XTREAM -> {
                            val updateXtreamServer: (String) -> Unit =
                                if (deviceClass.isTelevision) {
                                    { value -> applyRequiredInput { applyXtreamServerInput(value) } }
                                } else {
                                    { value -> applyRequiredInput { serverUrl = value } }
                                }
                            ProviderField(
                                serverUrl,
                                updateXtreamServer,
                                "Server URL",
                                "https://provider.example:443 or full get.php URL",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(manualFirstFocusRequester)
                                    .contentFocusTarget(
                                        enabled = manualFirstContentFocus,
                                        requestInitialFocus = manualFirstContentFocus,
                                    ),
                                keyboardType = KeyboardType.Uri,
                                nextLabel = "Username",
                                onImeAction = { value -> applyRequiredInput { applyXtreamServerInput(value) } },
                                advanceAfterNext = { value -> !xtreamServerInputCompletesCredentials(value) },
                            )
                            ProviderField(
                                username,
                                { value -> applyRequiredInput { username = value } },
                                "Username",
                                nextLabel = "Password",
                            )
                            SecretField(
                                password,
                                { value -> applyRequiredInput { password = value } },
                                "Password",
                            )
                        }
                        ProviderType.M3U -> {
                            M3uSourceControls(
                                playlistUrl = playlistUrl,
                                onPlaylistUrlChange = { value ->
                                    localError = null
                                    applyRequiredInput { applyM3uPlaylistInput(value) }
                                },
                                onPickFile = {
                                    localError = launchM3uFilePicker {
                                        filePicker.launch(M3U_FILE_PICKER_MIME_TYPES)
                                    }
                                },
                                playlistModifier = Modifier
                                    .focusRequester(manualFirstFocusRequester)
                                    .contentFocusTarget(
                                        enabled = manualFirstContentFocus,
                                        requestInitialFocus = manualFirstContentFocus,
                                    ),
                            )
                        }
                        ProviderType.STALKER -> {
                            ProviderField(
                                serverUrl,
                                { value -> applyRequiredInput { serverUrl = value } },
                                "Portal URL",
                                "http://portal.example/stalker_portal/c/",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(manualFirstFocusRequester)
                                    .contentFocusTarget(
                                        enabled = manualFirstContentFocus,
                                        requestInitialFocus = manualFirstContentFocus,
                                    ),
                                keyboardType = KeyboardType.Uri,
                                nextLabel = "MAG MAC address",
                            )
                            ProviderField(
                                macAddress,
                                { value -> applyRequiredInput { macAddress = normalizeStalkerMacInput(value) } },
                                "MAG MAC address",
                                "00:1A:79:XX:XX:XX",
                            )
                        }
                        ProviderType.JELLYFIN -> {
                            ProviderField(
                                serverUrl,
                                { value -> applyRequiredInput { serverUrl = value } },
                                "Jellyfin server URL",
                                "https://media.example",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(manualFirstFocusRequester)
                                    .contentFocusTarget(
                                        enabled = manualFirstContentFocus,
                                        requestInitialFocus = manualFirstContentFocus,
                                    ),
                                keyboardType = KeyboardType.Uri,
                                nextLabel = "Username",
                            )
                            ProviderField(
                                username,
                                { value -> applyRequiredInput { username = value } },
                                "Username",
                                nextLabel = "Password",
                            )
                            SecretField(
                                password,
                                { value -> applyRequiredInput { password = value } },
                                "Password",
                            )
                        }
                        ProviderType.CATALOG_SERVER -> {
                            ProviderField(
                                serverUrl,
                                { value -> applyRequiredInput { serverUrl = value } },
                                "OpenIPTV server URL",
                                "https://catalog.example.invalid",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(manualFirstFocusRequester)
                                    .contentFocusTarget(
                                        enabled = manualFirstContentFocus,
                                        requestInitialFocus = manualFirstContentFocus,
                                    ),
                                keyboardType = KeyboardType.Uri,
                                nextLabel = "Read username",
                            )
                            ProviderField(
                                username,
                                { value -> applyRequiredInput { username = value } },
                                "Read username",
                                nextLabel = "Read password",
                            )
                            SecretField(
                                password,
                                { value -> applyRequiredInput { password = value } },
                                "Read password",
                                nextLabel = "Bearer token (optional)",
                            )
                            SecretField(
                                accessToken,
                                { value -> applyRequiredInput { accessToken = value } },
                                "Bearer token (optional)",
                            )
                        }
                    }
                }

                val actionsBeforeAdvanced = !showAdvancedFields
                if (actionsBeforeAdvanced) {
                    ProviderEditorErrorCard(state.error ?: localError)
                    ProviderEditorSaveButton(
                        saving = state.saving,
                        saveEnabled = requiredFieldsReady,
                        syncOnSave = enabled,
                        onSave = ::saveProvider,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .contentFocusTarget(saveContentFocus, saveFocusRequester),
                    )
                }
                TvAdvancedToggle(advancedExpanded, { advancedExpanded = !advancedExpanded })
                if (actionsBeforeAdvanced) {
                    ProviderEditorCancelButton(
                        saving = state.saving,
                        onCancel = ::requestCancel,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    )
                }
                if (showAdvancedFields) {
                    ProviderField(name, { name = it }, "Profile name (optional)")
                    when (type) {
                        ProviderType.XTREAM -> {
                            ProviderField(epgUrl, ::applyUserEpgUrl, "Custom XMLTV URL (optional)", keyboardType = KeyboardType.Uri)
                        }
                        ProviderType.M3U -> {
                            ProviderField(epgUrl, ::applyUserEpgUrl, "XMLTV URL (optional)", keyboardType = KeyboardType.Uri)
                            ProviderField(username, { username = it }, "HTTP username (optional)")
                            SecretField(password, { password = it }, "HTTP password (optional)")
                        }
                        ProviderType.STALKER -> {
                            ProviderField(username, { username = it }, "Login (optional)")
                            SecretField(password, { password = it }, "Password (optional)")
                        }
                        ProviderType.JELLYFIN -> {
                            ProviderField(
                                accessToken,
                                { value -> applyRequiredInput { accessToken = value } },
                                "API token (optional)",
                                nextLabel = "User ID (optional)",
                            )
                            ProviderField(userId, { value -> applyRequiredInput { userId = value } }, "User ID (optional)")
                        }
                        ProviderType.CATALOG_SERVER -> Unit
                    }
                    ProviderField(userAgent, { userAgent = it }, "User-Agent")
                    ProviderTextArea(
                        value = headers,
                        onValueChange = { headers = it },
                        label = { Text("Custom request headers") },
                        supportingText = "One per line, for example: Referer: https://example.com",
                        modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Refresh every")
                        Slider(
                            value = syncHours.toFloat(),
                            onValueChange = { syncHours = it.toInt().coerceIn(1, 24) },
                            valueRange = 1f..24f,
                            steps = 22,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 16.dp)
                                .tvSliderVerticalDpadNavigation()
                                .semantics {
                                    contentDescription = "Refresh interval"
                                    stateDescription = "$syncHours hours"
                                }
                                .testTag(ProviderEditorTestTags.SyncIntervalSlider),
                        )
                        Text("$syncHours h", Modifier.width(45.dp))
                        Row(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = enabled,
                                    role = Role.Checkbox,
                                    onValueChange = { enabled = it },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(enabled, onCheckedChange = null)
                            Text("Enabled")
                        }
                    }
                }
                if (!actionsBeforeAdvanced) {
                    ProviderEditorErrorCard(state.error ?: localError)
                    ProviderEditorActions(
                        saving = state.saving,
                        saveEnabled = requiredFieldsReady,
                        syncOnSave = enabled,
                        onSave = ::saveProvider,
                        onCancel = ::requestCancel,
                        saveModifier = Modifier.contentFocusTarget(saveContentFocus, saveFocusRequester),
                    )
                }
            }
        }
        if (discardConfirmationVisible) {
            ProviderEditorDiscardDialog(
                onKeepEditing = { discardConfirmationVisible = false },
                onDiscard = {
                    discardConfirmationVisible = false
                    onCancel()
                },
            )
        }
    }
}

private val M3U_FILE_PICKER_MIME_TYPES = arrayOf("application/x-mpegURL", "audio/x-mpegurl", "text/*", "*/*")

internal fun launchM3uFilePicker(launch: () -> Unit): String? =
    runCatching { launch() }.fold(
        onSuccess = { null },
        onFailure = { m3uFilePickerUnavailableMessage() },
    )

internal fun m3uFilePickerUnavailableMessage(): String =
    "File picker unavailable on this device. Paste an M3U URL or content URI instead."

@Composable
private fun ProviderEditorErrorCard(error: String?, modifier: Modifier = Modifier) {
    if (error == null) return
    OutlinedCard(
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                liveRegion = LiveRegionMode.Assertive
                this.error(error)
            }
            .testTag(ProviderEditorTestTags.ErrorCard),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Error, null, tint = MaterialTheme.colorScheme.error)
            Text(
                error,
                Modifier.padding(start = 10.dp).testTag(ProviderEditorTestTags.ErrorText),
                color = MaterialTheme.colorScheme.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ProviderEditorActions(
    saving: Boolean,
    saveEnabled: Boolean,
    syncOnSave: Boolean,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    saveModifier: Modifier = Modifier,
) {
    val deviceClass = LocalAppDeviceClass.current

    if (deviceClass == AppDeviceClass.Phone) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ProviderEditorSaveButton(saving, saveEnabled, syncOnSave, onSave, saveModifier.fillMaxWidth().heightIn(min = 52.dp))
            ProviderEditorCancelButton(saving, onCancel, Modifier.fillMaxWidth().heightIn(min = 52.dp))
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ProviderEditorSaveButton(saving, saveEnabled, syncOnSave, onSave, saveModifier)
            ProviderEditorCancelButton(saving, onCancel)
        }
    }
}

@Composable
private fun ProviderEditorManualSetupButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.testTag(ProviderEditorTestTags.ManualSetupAction),
    ) {
        Icon(Icons.Rounded.Edit, null, Modifier.size(20.dp))
        Text("Manual setup", Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun ProviderQuickSetupControls(
    value: String,
    onValueChange: (String) -> Unit,
    pasteEnabled: Boolean,
    onPasteClipboard: () -> Unit,
    modifier: Modifier = Modifier,
    focusOnContentRequest: Boolean = true,
    focusPasteOnContentRequest: Boolean = false,
) {
    Row(
        modifier = modifier.focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ProviderField(
            value = value,
            onValueChange = onValueChange,
            label = "Auto-fill URL",
            placeholder = "Xtream get.php/player_api.php or M3U URL",
            modifier = Modifier.weight(1f).contentFocusTarget(
                enabled = focusOnContentRequest && !focusPasteOnContentRequest,
                requestInitialFocus = focusOnContentRequest && !focusPasteOnContentRequest,
            ),
            keyboardType = KeyboardType.Uri,
        )
        if (pasteEnabled) {
            FilledTonalButton(
                onClick = onPasteClipboard,
                modifier = Modifier
                    .heightIn(min = 64.dp)
                    .contentFocusTarget(
                        enabled = focusPasteOnContentRequest,
                        requestInitialFocus = focusPasteOnContentRequest,
                    )
                    .testTag(ProviderEditorTestTags.QuickSetupPasteAction),
            ) {
                Icon(Icons.Rounded.ContentPaste, null, Modifier.size(20.dp))
                Text("Paste", Modifier.padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ProviderEditorSaveButton(
    saving: Boolean,
    saveEnabled: Boolean,
    syncOnSave: Boolean,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val saveText = when {
        saving -> "Checking connection…"
        syncOnSave -> "Save and synchronize"
        else -> "Save provider"
    }
    Button(
        enabled = !saving && saveEnabled,
        onClick = onSave,
        modifier = modifier.testTag(ProviderEditorTestTags.SaveAction),
    ) {
        if (saving) Icon(Icons.Rounded.Sync, null) else Icon(Icons.Rounded.CheckCircle, null)
        Text(
            saveText,
            Modifier.padding(start = 8.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ProviderEditorCancelButton(
    saving: Boolean,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Stays enabled while the connection is checked: a slow provider must not trap the viewer.
    OutlinedButton(
        onClick = onCancel,
        modifier = modifier.testTag(ProviderEditorTestTags.CancelAction),
    ) {
        Text("Cancel")
    }
}

@Composable
private fun ProviderEditorDiscardDialog(
    onKeepEditing: () -> Unit,
    onDiscard: () -> Unit,
) {
    val keepEditingFocusRequester = remember { FocusRequester() }
    val television = LocalAppDeviceClass.current.isTelevision
    val actionModifier = if (television) Modifier.heightIn(min = 48.dp) else Modifier
    RouteModalActiveEffect()
    BackHandler(onBack = onKeepEditing)
    AlertDialog(
        onDismissRequest = onKeepEditing,
        containerColor = if (television) MaterialTheme.colorScheme.surface else AlertDialogDefaults.containerColor,
        modifier = Modifier
            .consumeTvModalEscapingKeys(onBack = onKeepEditing)
            .testTag(ProviderEditorTestTags.DiscardDialog),
        title = { Text("Discard provider changes?") },
        text = { Text("Your unsaved provider settings will be lost.") },
        confirmButton = {
            LaunchedEffect(keepEditingFocusRequester) {
                repeat(3) {
                    withFrameNanos { }
                    if (runCatching { keepEditingFocusRequester.requestFocus() }.getOrDefault(false)) {
                        return@LaunchedEffect
                    }
                }
            }
            TextButton(
                onClick = onKeepEditing,
                modifier = actionModifier
                    .focusRequester(keepEditingFocusRequester)
                    .televisionActionFocusOutline()
                    .testTag(ProviderEditorTestTags.KeepEditingAction),
            ) {
                Text("Keep editing")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDiscard,
                modifier = actionModifier.televisionActionFocusOutline().testTag(ProviderEditorTestTags.DiscardAction),
            ) {
                Text("Discard", color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun M3uSourceControls(
    playlistUrl: String,
    onPlaylistUrlChange: (String) -> Unit,
    onPickFile: () -> Unit,
    playlistModifier: Modifier = Modifier,
) {
    val deviceClass = LocalAppDeviceClass.current
    if (deviceClass == AppDeviceClass.Phone) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ProviderField(
                playlistUrl,
                onPlaylistUrlChange,
                "M3U URL or local content URI",
                modifier = Modifier.fillMaxWidth().then(playlistModifier),
                keyboardType = KeyboardType.Uri,
            )
            OutlinedButton(
                onClick = onPickFile,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(ProviderEditorTestTags.FilePicker),
            ) {
                Icon(Icons.Rounded.FileOpen, null)
                Text("Choose local playlist", Modifier.padding(start = 8.dp))
            }
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ProviderField(
                playlistUrl,
                onPlaylistUrlChange,
                "M3U URL or local content URI",
                modifier = Modifier.weight(1f).then(playlistModifier),
                keyboardType = KeyboardType.Uri,
            )
            OutlinedButton(
                onClick = onPickFile,
                modifier = Modifier.heightIn(min = 56.dp).testTag(ProviderEditorTestTags.FilePicker),
            ) {
                Icon(Icons.Rounded.FileOpen, null)
                Text("File", Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
private fun ProviderTypeSelector(
    value: ProviderType,
    onValueChange: (ProviderType) -> Unit,
    modifier: Modifier = Modifier,
    focusOnContentRequest: Boolean = true,
) {
    val deviceClass = LocalAppDeviceClass.current
    if (deviceClass.isTelevision) {
        val selectedTypeBringIntoViewRequester = remember { BringIntoViewRequester() }
        LaunchedEffect(value) {
            withFrameNanos { }
            selectedTypeBringIntoViewRequester.bringIntoView()
        }
        Row(
            modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProviderType.entries.forEach { candidate ->
                FilterChip(
                    selected = value == candidate,
                    onClick = { onValueChange(candidate) },
                    modifier = Modifier
                        .then(
                            if (candidate == value) {
                                Modifier.bringIntoViewRequester(selectedTypeBringIntoViewRequester)
                            } else {
                                Modifier
                            },
                        )
                        .contentFocusTarget(
                            enabled = focusOnContentRequest && candidate == value,
                            requestInitialFocus = focusOnContentRequest && candidate == value,
                        )
                        .televisionActionFocusOutline(radius = 8.dp)
                        .testTag(ProviderEditorTestTags.typeOption(candidate)),
                    label = { Text(candidate.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(candidate.icon(), null, Modifier.size(18.dp)) },
                )
            }
        }
    } else {
        var typeMenu by remember { mutableStateOf(false) }
        RouteModalActiveEffect(typeMenu)
        Box(modifier) {
            OutlinedButton(
                onClick = { typeMenu = true },
                modifier = Modifier.fillMaxWidth().testTag(ProviderEditorTestTags.TypeSelector),
            ) { Text(value.label) }
            DropdownMenu(
                expanded = typeMenu,
                onDismissRequest = { typeMenu = false },
                modifier = Modifier.consumeTvModalEscapingKeys(onBack = { typeMenu = false }),
            ) {
                ProviderType.entries.forEach { candidate ->
                    AppMenuItem(
                        text = { Text(candidate.label) },
                        onClick = { onValueChange(candidate); typeMenu = false },
                        modifier = Modifier.testTag(ProviderEditorTestTags.typeOption(candidate)),
                    )
                }
            }
        }
    }
}

@Composable
private fun TvAdvancedToggle(expanded: Boolean, onToggle: () -> Unit) {
    FilledTonalButton(onClick = onToggle, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
        Icon(Icons.Rounded.Settings, null, Modifier.size(20.dp))
        Text(if (expanded) "Hide advanced options" else "Advanced options", Modifier.padding(start = 8.dp))
    }
}

internal object ProviderEditorTestTags {
    val TextInputDialog = TvTextInputTestTags.Dialog
    val TextInputTitle = TvTextInputTestTags.Title
    val TextInputField = TvTextInputTestTags.Field
    val TextInputDone = TvTextInputTestTags.Done
    val TextInputNext = TvTextInputTestTags.Next
    val TextInputPaste = TvTextInputTestTags.Paste
    val TextInputClear = TvTextInputTestTags.Clear
    val TextInputCancel = TvTextInputTestTags.Cancel
    const val FilePicker = "provider-file-picker"
    const val SaveAction = "provider-save-action"
    const val CancelAction = "provider-cancel-action"
    const val TypeSelector = "provider-type-selector"
    const val ManualSetupAction = "provider-manual-setup-action"
    const val QuickSetupPasteAction = "provider-quick-setup-paste-action"
    const val SyncIntervalSlider = "provider-sync-interval-slider"
    const val ErrorCard = "provider-error-card"
    const val ErrorText = "provider-error-text"
    const val DiscardDialog = "provider-discard-dialog"
    const val DiscardAction = "provider-discard-action"
    const val KeepEditingAction = "provider-keep-editing-action"

    fun field(label: String): String = "provider-field-${label.lowercase().filter { it.isLetterOrDigit() }}"
    fun typeOption(type: ProviderType): String = "provider-type-${type.name.lowercase()}"
}

internal object TvTextInputTestTags {
    const val Dialog = "tv-text-input-dialog"
    const val Title = "tv-text-input-title"
    const val Field = "tv-text-input-field"
    const val Done = "tv-text-input-done"
    const val Next = "tv-text-input-next"
    const val Paste = "tv-text-input-paste"
    const val Clear = "tv-text-input-clear"
    const val Cancel = "tv-text-input-cancel"
}

internal class TvFieldEditorController(
    val activeFieldKey: String?,
    val openField: (String) -> Unit,
    val closeField: () -> Unit,
)

internal val LocalTvFieldEditorController = staticCompositionLocalOf<TvFieldEditorController?> { null }
private const val TvKeyboardAlignmentImeOptions = "horizontalAlignment=center"
private val TvTextInputDialogDefaultHorizontalPadding = 48.dp
private val TvTextInputDialogDefaultVerticalPadding = 42.dp
private val TvTextInputDialogCompactHorizontalPadding = 24.dp
private val TvTextInputDialogCompactVerticalPadding = 16.dp

internal fun tvTextInputDialogHorizontalPadding(viewportWidth: Dp): Dp =
    if (viewportWidth < 420.dp) TvTextInputDialogCompactHorizontalPadding else TvTextInputDialogDefaultHorizontalPadding

internal fun tvTextInputDialogVerticalPadding(viewportHeight: Dp): Dp =
    if (viewportHeight < 420.dp) TvTextInputDialogCompactVerticalPadding else TvTextInputDialogDefaultVerticalPadding

internal fun tvTextInputDialogSurfaceMaxHeight(viewportHeight: Dp): Dp {
    val verticalPadding = tvTextInputDialogVerticalPadding(viewportHeight)
    return (viewportHeight - verticalPadding - verticalPadding).coerceAtLeast(240.dp)
}

@Composable
private fun rememberClipboardText(): String {
    val context = LocalContext.current
    var clipboardText by remember(context) { mutableStateOf(context.clipboardText()) }
    DisposableEffect(context) {
        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            clipboardText = context.clipboardText()
        }
        clipboard?.addPrimaryClipChangedListener(listener)
        onDispose {
            clipboard?.removePrimaryClipChangedListener(listener)
        }
    }
    return clipboardText
}

private fun android.content.Context.clipboardText(): String =
    (getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? ClipboardManager)
        ?.primaryClip
        ?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)
        ?.coerceToText(this)
        ?.toString()
        .orEmpty()

@Composable
private fun ProviderField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String = "",
    modifier: Modifier = Modifier.fillMaxWidth(),
    secret: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    nextLabel: String? = null,
    onImeAction: (String) -> Unit = {},
    advanceAfterNext: (String) -> Boolean = { true },
    fieldKey: String? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    if (deviceClass.isTelevision) {
        TvEditableField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            placeholder = placeholder,
            modifier = modifier,
            secret = secret,
            keyboardType = keyboardType,
            nextLabel = nextLabel,
            fieldKey = fieldKey,
            selectAllOnOpen = false,
            advanceAfterNext = advanceAfterNext,
        )
        return
    }
    val focusManager = LocalFocusManager.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = if (placeholder.isBlank()) null else ({ Text(placeholder) }),
        modifier = modifier.testTag(fieldKey ?: ProviderEditorTestTags.field(label)),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (secret) KeyboardType.Password else keyboardType,
            imeAction = if (nextLabel == null) ImeAction.Done else ImeAction.Next,
        ),
        keyboardActions = KeyboardActions(
            onNext = {
                onImeAction(value)
                if (advanceAfterNext(value)) {
                    focusManager.moveFocus(FocusDirection.Next)
                } else {
                    focusManager.clearFocus()
                }
            },
            onDone = {
                onImeAction(value)
                focusManager.clearFocus()
            },
        ),
        singleLine = true,
    )
}

@Composable
private fun SecretField(value: String, onValueChange: (String) -> Unit, label: String, nextLabel: String? = null) {
    ProviderField(value, onValueChange, label, secret = true, nextLabel = nextLabel)
}

@Composable
private fun ProviderTextArea(
    value: String,
    onValueChange: (String) -> Unit,
    label: @Composable () -> Unit,
    supportingText: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    val deviceClass = LocalAppDeviceClass.current
    val labelText = "Custom request headers"
    if (deviceClass.isTelevision) {
        TvEditableField(
            value = value,
            onValueChange = onValueChange,
            label = labelText,
            placeholder = supportingText,
            modifier = modifier,
            singleLine = false,
            selectAllOnOpen = false,
        )
        return
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        modifier = modifier,
        supportingText = { Text(supportingText) },
        minLines = 4,
    )
}

@Composable
private fun TvEditableField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String = "",
    modifier: Modifier = Modifier.fillMaxWidth(),
    secret: Boolean = false,
    singleLine: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    nextLabel: String? = null,
    fieldKey: String? = null,
    finalImeAction: ImeAction = ImeAction.Done,
    doneText: String = "Done",
    selectAllOnOpen: Boolean = true,
    advanceAfterNext: (String) -> Boolean = { true },
    searchPresentation: Boolean = false,
    onDraftChange: ((String) -> Unit)? = null,
    suggestions: (@Composable (String, (String) -> Unit, FocusRequester, FocusRequester) -> Unit)? = null,
) {
    val resolvedFieldKey = remember(label, fieldKey) { fieldKey ?: ProviderEditorTestTags.field(label) }
    val nextFieldKey = remember(nextLabel) { nextLabel?.let(ProviderEditorTestTags::field) }
    val editorController = LocalTvFieldEditorController.current
    var localEditing by remember { mutableStateOf(false) }
    val editing = editorController?.activeFieldKey == resolvedFieldKey || (editorController == null && localEditing)
    var restoreFocus by remember { mutableStateOf(false) }
    val buttonFocusRequester = remember { FocusRequester() }
    val displayValue = when {
        secret && value.isNotBlank() -> "Saved"
        value.isNotBlank() -> value
        placeholder.isNotBlank() -> placeholder
        else -> "Not set"
    }
    LaunchedEffect(restoreFocus) {
        if (restoreFocus) {
            withFrameNanos { }
            runCatching { buttonFocusRequester.requestFocus() }
            restoreFocus = false
        }
    }
    fun openEditor() {
        if (editorController != null) {
            editorController.openField(resolvedFieldKey)
        } else {
            localEditing = true
        }
    }
    fun closeEditor() {
        if (editorController != null) {
            editorController.closeField()
        } else {
            localEditing = false
        }
        restoreFocus = true
    }
    fun saveAndNext(text: String) {
        onValueChange(text)
        if (advanceAfterNext(text) && nextFieldKey != null && editorController != null) {
            editorController.openField(nextFieldKey)
        } else {
            closeEditor()
        }
    }
    OutlinedButton(
        onClick = { openEditor() },
        modifier = modifier
            .heightIn(min = if (singleLine) 64.dp else 92.dp)
            .then(if (searchPresentation) Modifier.televisionActionFocusOutline() else Modifier)
            .focusRequester(buttonFocusRequester)
            .testTag(resolvedFieldKey),
        shape = if (searchPresentation) RoundedCornerShape(24.dp) else ButtonDefaults.outlinedShape,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                label,
                style = if (searchPresentation) MaterialTheme.typography.labelMedium.copy(
                    fontSize = 14.sp, lineHeight = 20.sp,
                ) else MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                displayValue,
                style = if (searchPresentation) MaterialTheme.typography.bodyLarge.copy(
                    fontSize = 18.sp, lineHeight = 24.sp,
                ) else LocalTextStyle.current,
                color = if (value.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = if (singleLine) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.Rounded.Edit, "Edit $label", Modifier.size(20.dp))
    }
    if (editing) {
        TvTextInputDialog(
            label = label,
            value = value,
            placeholder = placeholder,
            secret = secret,
            singleLine = singleLine,
            keyboardType = keyboardType,
            finalImeAction = finalImeAction,
            doneText = doneText,
            selectAllOnOpen = selectAllOnOpen,
            onDismiss = { onDraftChange?.invoke(value); closeEditor() },
            onSave = {
                onValueChange(it)
                closeEditor()
            },
            onNext = if (nextFieldKey == null) null else ::saveAndNext,
            onDraftChange = onDraftChange,
            suggestions = suggestions,
        )
    }
}

@Composable
private fun TvTextInputDialog(
    label: String,
    value: String,
    placeholder: String,
    secret: Boolean,
    singleLine: Boolean,
    keyboardType: KeyboardType,
    finalImeAction: ImeAction,
    doneText: String,
    selectAllOnOpen: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    onNext: ((String) -> Unit)?,
    onDraftChange: ((String) -> Unit)? = null,
    suggestions: (@Composable (String, (String) -> Unit, FocusRequester, FocusRequester) -> Unit)? = null,
) {
    val context = LocalContext.current
    val actionLabelStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, lineHeight = 20.sp)
    var draft by remember(label, value, selectAllOnOpen) {
        mutableStateOf(TextFieldValue(text = value, selection = tvTextInputInitialSelection(value, selectAllOnOpen)))
    }
    LaunchedEffect(draft.text) { onDraftChange?.invoke(draft.text) }
    val clipboardText = rememberClipboardText()
    var keepInitialSelection by remember(label, value, selectAllOnOpen) { mutableStateOf(selectAllOnOpen && value.isNotEmpty()) }
    val fieldFocusRequester = remember { FocusRequester() }
    val suggestionFocusRequester = remember { FocusRequester() }
    val assistance = LocalSearchAssistanceUi.current
    val hasSuggestions = suggestions != null && assistance?.data?.let {
        it.suggestions.isNotEmpty() || (draft.text.isBlank() && it.recentSearches.isNotEmpty())
    } == true
    // Fire TV returns IME dismissal focus to Search. Down must bypass the editable field
    // when choices exist, otherwise focusing that field immediately reopens the native IME.
    val actionDownRequester = if (hasSuggestions) suggestionFocusRequester else fieldFocusRequester
    val pasteFocusRequester = remember { FocusRequester() }
    val clearFocusRequester = remember { FocusRequester() }
    val cancelFocusRequester = remember { FocusRequester() }
    val doneFocusRequester = remember { FocusRequester() }
    val nextFocusRequester = remember { FocusRequester() }
    val primaryActionFocusRequester = if (onNext == null) doneFocusRequester else nextFocusRequester
    val imeAction = when {
        singleLine && onNext != null -> ImeAction.Next
        singleLine -> finalImeAction
        else -> ImeAction.Default
    }
    RouteModalActiveEffect()
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .consumeTvModalEscapingKeys(onBack = onDismiss),
            contentAlignment = Alignment.TopCenter,
        ) {
            val dialogWindow = LocalWindowInfo.current
            LaunchedEffect(label, value, selectAllOnOpen) {
                // This effect must belong to the dialog's subcomposition: the field is
                // not attached when the parent composition first opens the window.
                snapshotFlow { dialogWindow.isWindowFocused }.first { it }
                withFrameNanos { }
                fieldFocusRequester.requestFocus()
                withFrameNanos { }
                if (draft.text == value) {
                    draft = draft.copy(selection = tvTextInputInitialSelection(draft.text, selectAllOnOpen))
                }
                // Run once per field/value, so closing the IME does not reopen it.
            }
            val horizontalPadding = tvTextInputDialogHorizontalPadding(maxWidth)
            val verticalPadding = tvTextInputDialogVerticalPadding(maxHeight)
            Surface(
                modifier = Modifier
                    .padding(horizontal = horizontalPadding, vertical = verticalPadding)
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .heightIn(max = tvTextInputDialogSurfaceMaxHeight(maxHeight))
                    .testTag(TvTextInputTestTags.Dialog),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp,
            ) {
                Column(
                    Modifier
                        .padding(28.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Text(
                        label,
                        modifier = Modifier.fillMaxWidth().testTag(TvTextInputTestTags.Title),
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (clipboardText.isNotBlank() || draft.text.isNotBlank()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.CenterVertically) {
                            if (clipboardText.isNotBlank()) {
                                TextButton(
                                    onClick = {
                                        draft = TextFieldValue(
                                            text = clipboardText,
                                            selection = TextRange(0, clipboardText.length),
                                        )
                                        keepInitialSelection = false
                                        runCatching { fieldFocusRequester.requestFocus() }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
                                        .tvTextInputActionFocus(pasteFocusRequester, fieldFocusRequester)
                                        .testTag(TvTextInputTestTags.Paste),
                                ) { Text("Paste", style = actionLabelStyle) }
                                Spacer(Modifier.width(8.dp))
                            }
                            if (draft.text.isNotBlank()) {
                                TextButton(
                                    onClick = {
                                        draft = TextFieldValue("")
                                        keepInitialSelection = false
                                        runCatching { fieldFocusRequester.requestFocus() }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
                                        .tvTextInputActionFocus(clearFocusRequester, fieldFocusRequester)
                                        .testTag(TvTextInputTestTags.Clear),
                                ) { Text("Clear", style = actionLabelStyle) }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
                                .tvTextInputActionFocus(cancelFocusRequester, actionDownRequester)
                                .testTag(TvTextInputTestTags.Cancel),
                        ) { Text("Cancel", style = actionLabelStyle) }
                        Spacer(Modifier.width(8.dp))
                        if (onNext == null) {
                            Button(
                                onClick = { onSave(draft.text) },
                                modifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
                                    .tvTextInputActionFocus(doneFocusRequester, actionDownRequester)
                                    .testTag(TvTextInputTestTags.Done),
                            ) { Text(doneText, style = actionLabelStyle) }
                        } else {
                            TextButton(
                                onClick = { onSave(draft.text) },
                                modifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
                                    .tvTextInputActionFocus(doneFocusRequester, actionDownRequester)
                                    .testTag(TvTextInputTestTags.Done),
                            ) { Text(doneText, style = actionLabelStyle) }
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = { onNext(draft.text) },
                                modifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
                                    .tvTextInputActionFocus(nextFocusRequester, fieldFocusRequester)
                                    .testTag(TvTextInputTestTags.Next),
                            ) { Text("Next", style = actionLabelStyle) }
                        }
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { next ->
                            val initialSelection = tvTextInputInitialSelection(next.text, selectAllOnOpen)
                            draft = if (
                                keepInitialSelection &&
                                next.text == value &&
                                next.selection.collapsed &&
                                next.selection.end == next.text.length
                            ) {
                                next.copy(selection = initialSelection)
                            } else {
                                if (next.text != value || next.selection != initialSelection) {
                                    keepInitialSelection = false
                                }
                                next
                            }
                        },
                        placeholder = if (placeholder.isBlank()) null else ({ Text(placeholder) }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = if (singleLine) 0.dp else 150.dp)
                            .focusProperties { if (hasSuggestions) down = suggestionFocusRequester }
                            .onPreviewKeyEvent { event ->
                                val native = event.nativeKeyEvent
                                if (hasSuggestions && native.keyCode == NativeKeyEvent.KEYCODE_DPAD_DOWN) {
                                    if (native.action == NativeKeyEvent.ACTION_DOWN) suggestionFocusRequester.requestFocus()
                                    true
                                } else false
                            }
                            .tvTextInputFieldFocus(fieldFocusRequester, primaryActionFocusRequester)
                            .testTag(TvTextInputTestTags.Field),
                        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (secret) KeyboardType.Password else keyboardType,
                            imeAction = imeAction,
                            platformImeOptions = PlatformImeOptions(privateImeOptions = TvKeyboardAlignmentImeOptions),
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = { onSave(draft.text) },
                            onNext = { onNext?.invoke(draft.text) },
                            onSearch = { onSave(draft.text) },
                        ),
                        singleLine = singleLine,
                        minLines = if (singleLine) 1 else 5,
                        maxLines = if (singleLine) 1 else 10,
                    )
                    suggestions?.invoke(draft.text, onSave, fieldFocusRequester, suggestionFocusRequester)
                }
            }
        }
    }
}

private fun tvTextInputInitialSelection(text: String, selectAllOnOpen: Boolean): TextRange =
    if (selectAllOnOpen && text.isNotEmpty()) TextRange(0, text.length) else TextRange(text.length)

private fun Modifier.tvTextInputFieldFocus(
    fieldFocusRequester: FocusRequester,
    primaryActionFocusRequester: FocusRequester,
): Modifier = focusRequester(fieldFocusRequester).onPreviewKeyEvent { event ->
    val nativeEvent = event.nativeKeyEvent
    if (nativeEvent.keyCode != NativeKeyEvent.KEYCODE_DPAD_UP) return@onPreviewKeyEvent false
    if (nativeEvent.action == NativeKeyEvent.ACTION_DOWN) {
        runCatching { primaryActionFocusRequester.requestFocus() }
    }
    nativeEvent.action == NativeKeyEvent.ACTION_DOWN || nativeEvent.action == NativeKeyEvent.ACTION_UP
}

private fun Modifier.tvTextInputActionFocus(
    actionFocusRequester: FocusRequester,
    fieldFocusRequester: FocusRequester,
): Modifier = focusRequester(actionFocusRequester).onPreviewKeyEvent { event ->
    val nativeEvent = event.nativeKeyEvent
    if (nativeEvent.keyCode != NativeKeyEvent.KEYCODE_DPAD_DOWN) return@onPreviewKeyEvent false
    if (nativeEvent.action == NativeKeyEvent.ACTION_DOWN) {
        runCatching { fieldFocusRequester.requestFocus() }
    }
    nativeEvent.action == NativeKeyEvent.ACTION_DOWN || nativeEvent.action == NativeKeyEvent.ACTION_UP
}

internal fun providerRequiredFieldsReady(
    type: ProviderType,
    serverUrl: String,
    playlistUrl: String,
    username: String,
    password: String,
    macAddress: String,
    accessToken: String,
    userId: String,
): Boolean = when (type) {
    ProviderType.XTREAM -> serverUrl.isNotBlank() && username.isNotBlank() && password.isNotBlank()
    ProviderType.M3U -> playlistUrl.isNotBlank()
    ProviderType.STALKER -> serverUrl.isNotBlank() && isCompleteStalkerMacInput(macAddress)
    ProviderType.JELLYFIN -> serverUrl.isNotBlank() &&
        ((username.isNotBlank() && password.isNotBlank()) || (accessToken.isNotBlank() && userId.isNotBlank()))
    ProviderType.CATALOG_SERVER -> serverUrl.isNotBlank() &&
        ((username.isNotBlank() && password.isNotBlank()) || accessToken.isNotBlank())
}

internal fun normalizeStalkerMacInput(value: String): String {
    val trimmed = value.trim()
    if (!isCompleteStalkerMacInput(trimmed)) return trimmed.uppercase()
    return trimmed
        .filter { it.isStalkerMacHexDigit() }
        .uppercase()
        .chunked(2)
        .joinToString(":")
}

internal fun isCompleteStalkerMacInput(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.isBlank()) return false
    if (!trimmed.all { it.isWhitespace() || it == ':' || it == '-' || it == '.' || it.isStalkerMacHexDigit() }) {
        return false
    }
    return trimmed.count { it.isStalkerMacHexDigit() } == 12
}

private fun Char.isStalkerMacHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

internal data class ProviderEpgDraft(
    val value: String = "",
    val userEdited: Boolean = false,
) {
    companion object {
        val Saver = listSaver<ProviderEpgDraft, Any>(
            save = { listOf(it.value, it.userEdited) },
            restore = { ProviderEpgDraft(it[0] as String, it[1] as Boolean) },
        )
    }

    fun applyDerived(value: String): ProviderEpgDraft =
        if (userEdited) this else copy(value = value)

    fun clearDerived(): ProviderEpgDraft =
        if (userEdited) this else copy(value = "")

    fun applyUser(value: String): ProviderEpgDraft =
        copy(value = value, userEdited = true)
}

private fun defaultProviderName(type: ProviderType): String = when (type) {
    ProviderType.XTREAM -> "Xtream provider"
    ProviderType.M3U -> "M3U playlist"
    ProviderType.STALKER -> "Stalker portal"
    ProviderType.JELLYFIN -> "Jellyfin server"
    ProviderType.CATALOG_SERVER -> "OpenIPTV server"
}

private fun sanitizedProviderProfile(
    original: ProviderProfile?,
    type: ProviderType,
    name: String,
    serverUrl: String,
    playlistUrl: String,
    epgUrl: String,
    userAgent: String,
    macAddress: String,
    enabled: Boolean,
    syncHours: Int,
): ProviderProfile {
    val trimmedServer = serverUrl.trim()
    val trimmedPlaylist = playlistUrl.trim()
    return ProviderProfile(
        id = original?.id ?: 0,
        configurationRevision = original?.configurationRevision ?: 0,
        name = name,
        type = type,
        serverUrl = if (type == ProviderType.M3U) "" else trimmedServer,
        playlistUrl = if (type == ProviderType.M3U) trimmedPlaylist else "",
        epgUrl = if (type == ProviderType.XTREAM || type == ProviderType.M3U) epgUrl.trim() else "",
        userAgent = userAgent.trim().ifBlank { ProviderProfile.DEFAULT_USER_AGENT },
        macAddress = if (type == ProviderType.STALKER) normalizeStalkerMacInput(macAddress) else "",
        enabled = enabled,
        syncIntervalHours = syncHours,
        lastSyncAt = original?.lastSyncAt,
        lastSyncError = null,
        createdAt = original?.createdAt ?: System.currentTimeMillis(),
    )
}

private fun sanitizedProviderSecrets(
    type: ProviderType,
    username: String,
    password: String,
    accessToken: String,
    userId: String,
    headers: String,
): ProviderSecrets = ProviderSecrets(
    username = when (type) {
        ProviderType.XTREAM, ProviderType.M3U, ProviderType.STALKER, ProviderType.JELLYFIN, ProviderType.CATALOG_SERVER -> username.trim()
    },
    password = when (type) {
        ProviderType.XTREAM, ProviderType.M3U, ProviderType.STALKER, ProviderType.JELLYFIN, ProviderType.CATALOG_SERVER -> password
    },
    accessToken = if (type == ProviderType.JELLYFIN || type == ProviderType.CATALOG_SERVER) accessToken.trim() else "",
    userId = if (type == ProviderType.JELLYFIN) userId.trim() else "",
    customHeaders = parseHeaders(headers),
)

private enum class ParentalPinDialogMode {
    VerifyChange,
    EnterNew,
    ConfirmNew,
    VerifyRemove,
}

@Composable
internal fun SettingsScreen(
    state: AppUiState,
    viewModel: AppViewModel,
    pinOperations: SettingsPinOperations = viewModel.settingsPinOperations(),
) {
    var pinDialogMode by remember(state.accountBoundaryEpoch) { mutableStateOf<ParentalPinDialogMode?>(null) }
    var currentPin by remember(state.accountBoundaryEpoch) { mutableStateOf<String?>(null) }
    var pendingNewPin by remember(state.accountBoundaryEpoch) { mutableStateOf<String?>(null) }
    var pinSubmitting by remember(state.accountBoundaryEpoch) { mutableStateOf(false) }
    var pinError by remember(state.accountBoundaryEpoch) { mutableStateOf<String?>(null) }
    var hasParentalPin by remember(state.accountBoundaryEpoch) { mutableStateOf(pinOperations.hasPin()) }
    var pinDialogHasPin by remember(state.accountBoundaryEpoch) { mutableStateOf(false) }
    var pinDialogSession by remember(state.accountBoundaryEpoch) { mutableIntStateOf(0) }
    var pinRequestId by remember(state.accountBoundaryEpoch) { mutableIntStateOf(0) }
    DisposableEffect(state.accountBoundaryEpoch) {
        onDispose {
            pinDialogSession++
            currentPin = null
            pendingNewPin = null
        }
    }
    var subtitleConfiguration by remember(state.accountBoundaryEpoch) { mutableStateOf<SubtitleConfigurationStatus?>(null) }
    var subtitleApiKey by remember(state.accountBoundaryEpoch) { mutableStateOf("") }
    var subtitleUsername by remember(state.accountBoundaryEpoch) { mutableStateOf("") }
    var subtitlePassword by remember(state.accountBoundaryEpoch) { mutableStateOf("") }
    var subtitleConfigurationLoading by remember(state.accountBoundaryEpoch) { mutableStateOf(true) }
    var subtitleConfigurationSaving by remember(state.accountBoundaryEpoch) { mutableStateOf(false) }
    var subtitleConfigurationError by remember(state.accountBoundaryEpoch) { mutableStateOf<String?>(null) }
    LaunchedEffect(viewModel, state.accountBoundaryEpoch) {
        viewModel.loadSubtitleProviderConfiguration { status, error ->
            subtitleConfiguration = status
            subtitleUsername = status.username
            subtitleConfigurationError = error
            subtitleConfigurationLoading = false
        }
    }
    fun closePinDialog() {
        pinDialogSession++
        pinDialogMode = null
        currentPin = null
        pendingNewPin = null
        pinSubmitting = false
        pinError = null
    }
    fun openPinDialog(mode: ParentalPinDialogMode) {
        pinDialogSession++
        hasParentalPin = pinOperations.hasPin()
        pinDialogHasPin = hasParentalPin
        currentPin = null
        pendingNewPin = null
        pinSubmitting = false
        pinError = null
        pinDialogMode = mode
    }
    val deviceClass = LocalAppDeviceClass.current
    val settingsGroups: @Composable () -> Unit = {
        // TV is always dark and has no wallpaper colours, so it has no Appearance section.
        if (!deviceClass.isTelevision) {
            SettingsGroup("Appearance") {
                ToggleSetting(
                    title = "Dark theme",
                    description = null,
                    checked = state.settings.darkTheme,
                    switchModifier = Modifier
                        .contentFocusTarget()
                        .testTag(SettingsTestTags.DarkTheme),
                ) {
                    viewModel.updateSettings { settings -> settings.copy(darkTheme = it) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    ToggleSetting("Dynamic colors", "Use the device wallpaper palette", state.settings.dynamicColors) {
                        viewModel.updateSettings { settings -> settings.copy(dynamicColors = it) }
                    }
                }
            }
        }
        SettingsGroup("Playback") {
            EnumSetting(
                "Buffer profile",
                state.settings.bufferProfile.label,
                BufferProfile.entries.map { it.label },
                currentDescription = state.settings.bufferProfile.description,
            ) { selected ->
                BufferProfile.entries.firstOrNull { it.label == selected }?.let { profile ->
                    viewModel.updateSettings { it.copy(bufferProfile = profile) }
                }
            }
            if (deviceClass.isTelevision) {
                EnumSetting(
                    "Discovery previews",
                    state.settings.previewMode.label,
                    PreviewMode.entries.map(PreviewMode::label),
                    currentDescription = state.settings.previewMode.description,
                ) { selected ->
                    PreviewMode.entries.firstOrNull { it.label == selected }?.let { previewMode ->
                        viewModel.updateSettings { it.copy(previewMode = previewMode) }
                    }
                }
            }
            ToggleSetting("Play next episode", "Continue a series automatically", state.settings.autoPlayNextEpisode) {
                viewModel.updateSettings { settings -> settings.copy(autoPlayNextEpisode = it) }
            }
            ToggleSetting(
                "Skip intros and recaps automatically",
                "Where an episode marks them, once each; seek back to watch one",
                state.settings.autoSkipIntroRecap,
            ) {
                viewModel.updateSettings { settings -> settings.copy(autoSkipIntroRecap = it) }
            }
            ToggleSetting("Use external player by default", "Falls back to the built-in player when no compatible app is installed", state.settings.useExternalPlayer) {
                viewModel.updateSettings { settings -> settings.copy(useExternalPlayer = it) }
            }
        }
        SettingsGroup("Subtitles") {
            EnumSetting(
                "Subtitle size",
                state.settings.subtitleSize.label,
                SubtitleSize.entries.map(SubtitleSize::label),
                currentDescription = "Applies to the built-in player.",
            ) { selected ->
                SubtitleSize.entries.firstOrNull { it.label == selected }?.let { subtitleSize ->
                    viewModel.updateSettings { it.copy(subtitleSize = subtitleSize) }
                }
            }
            EnumSetting(
                "Subtitle appearance",
                state.settings.subtitleStyle.label,
                SubtitleStyle.entries.map(SubtitleStyle::label),
                currentDescription = state.settings.subtitleStyle.description,
            ) { selected ->
                SubtitleStyle.entries.firstOrNull { it.label == selected }?.let { subtitleStyle ->
                    viewModel.updateSettings { it.copy(subtitleStyle = subtitleStyle) }
                }
            }
            EnumSetting(
                "Preferred subtitle language",
                state.settings.subtitleLanguage.label,
                SubtitleLanguage.entries.map(SubtitleLanguage::label),
                currentDescription = "Used for automatic embedded subtitles and online searches. A show-specific choice overrides it.",
            ) { selected ->
                SubtitleLanguage.entries.firstOrNull { it.label == selected }?.let { subtitleLanguage ->
                    viewModel.updateSettings { it.copy(subtitleLanguage = subtitleLanguage) }
                }
            }
            SubtitleExtraLanguagesSetting(state.settings) { languages ->
                viewModel.updateSettings { it.copy(subtitleExtraLanguages = languages) }
            }
            // The OpenSubtitles account comes last: most viewers never need it.
            HorizontalDivider()
            Text(
                "Online subtitles",
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            SubtitleProviderSettings(
                configuration = subtitleConfiguration,
                apiKey = subtitleApiKey,
                onApiKeyChange = { subtitleApiKey = it },
                username = subtitleUsername,
                onUsernameChange = { subtitleUsername = it },
                password = subtitlePassword,
                onPasswordChange = { subtitlePassword = it },
                loading = subtitleConfigurationLoading,
                saving = subtitleConfigurationSaving,
                errorMessage = subtitleConfigurationError,
                onSave = {
                    subtitleConfigurationLoading = true
                    subtitleConfigurationSaving = true
                    subtitleConfigurationError = null
                    viewModel.configureSubtitleProvider(
                        apiKey = subtitleApiKey,
                        username = subtitleUsername,
                        password = subtitlePassword,
                    ) { status, error ->
                        subtitleConfigurationLoading = false
                        subtitleConfigurationSaving = false
                        subtitleConfigurationError = error
                        if (status != null) {
                            subtitleConfiguration = status
                            subtitleUsername = status.username
                            subtitleApiKey = ""
                            subtitlePassword = ""
                        }
                    }
                },
                onRemove = {
                    subtitleConfigurationLoading = true
                    subtitleConfigurationError = null
                    viewModel.clearSubtitleProviderConfiguration { error ->
                        subtitleConfigurationLoading = false
                        subtitleConfigurationError = error
                        if (error == null) {
                            subtitleConfiguration = SubtitleConfigurationStatus(
                                configured = false,
                                username = "",
                                accountConfigured = false,
                            )
                            subtitleApiKey = ""
                            subtitleUsername = ""
                            subtitlePassword = ""
                        }
                    }
                },
            )
        }
        SettingsGroup("Startup") {
            EnumSetting("Start on", state.settings.startupPreference.label, StartupScreenPreference.entries.map { it.label }) { selected ->
                StartupScreenPreference.entries.firstOrNull { it.label == selected }?.let { preference ->
                    viewModel.updateSettings { it.copy(startupPreference = preference) }
                }
            }
        }
        SettingsGroup("Guide") {
            val offsetLabel = countLabel(state.settings.epgOffsetMinutes, "minute")
            Text("Guide time offset: $offsetLabel", fontWeight = FontWeight.SemiBold)
            Slider(
                value = state.settings.epgOffsetMinutes.toFloat(),
                onValueChange = { value -> viewModel.updateSettings { it.copy(epgOffsetMinutes = value.toInt()) } },
                valueRange = -720f..720f,
                steps = 47,
                modifier = Modifier
                    .tvSliderVerticalDpadNavigation()
                    .semantics {
                        contentDescription = "Guide time offset"
                        stateDescription = offsetLabel
                    }
                    .testTag(SettingsTestTags.EpgOffsetSlider),
            )
            Text("Sync your providers again after changing the offset.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        SettingsGroup("Sports") {
            ToggleSetting(
                "Big match alerts",
                "A short prompt when a major match is about to start while you browse. Reminders you set always prompt.",
                state.settings.bigMatchAlerts,
            ) {
                viewModel.updateSettings { settings -> settings.copy(bigMatchAlerts = it) }
            }
        }
        SettingsGroup("Parental controls") {
            ToggleSetting("Hide adult categories", "A parental PIN is required to turn this off when one is set", state.settings.adultContentHidden) {
                viewModel.setAdultContentHidden(it)
            }
            key(state.accountBoundaryEpoch) {
                ParentalPinActions(
                    hasParentalPin = hasParentalPin,
                    onSetOrChangePin = {
                        openPinDialog(if (pinOperations.hasPin()) ParentalPinDialogMode.VerifyChange else ParentalPinDialogMode.EnterNew)
                    },
                    onRemovePin = { openPinDialog(ParentalPinDialogMode.VerifyRemove) },
                )
            }
        }
        SettingsGroup("Diagnostics") {
            ToggleSetting("Playback diagnostics", "Add an on-demand diagnostics button to the player", state.settings.diagnosticsEnabled) {
                viewModel.updateSettings { settings -> settings.copy(diagnosticsEnabled = it) }
            }
            state.stats.entries.sortedBy { DiagnosticsCountLabels.keys.indexOf(it.key) }.forEach { (key, count) ->
                Row(Modifier.fillMaxWidth()) {
                    Text(DiagnosticsCountLabels[key] ?: key.replace('_', ' ').replaceFirstChar { it.uppercase() }, Modifier.weight(1f))
                    Text(NumberFormat.getIntegerInstance().format(count), fontWeight = FontWeight.SemiBold)
                }
            }
        }
        AccountSettingsGroup()
        SettingsGroup("About") {
            Text("Open IPTV ${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.SemiBold)
            Text("A player only. It contains no channels, subscriptions, or media catalogues.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Provider secrets are protected with Android Keystore and omitted from diagnostics. Synced catalog data stays in app-private storage.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            // TMDB's terms require this notice wherever its episode text or images are shown.
            Text(
                TMDB_ATTRIBUTION_NOTICE,
                modifier = Modifier.testTag(SettingsTestTags.TmdbAttribution),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // The skip intro, recap and credits markers are SkipDB's open data (ODbL), which asks
            // for credit where it is used.
            Text(
                SKIPDB_ATTRIBUTION_NOTICE,
                modifier = Modifier.testTag(SettingsTestTags.SkipDbAttribution),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (deviceClass.isTelevision) {
        // One section at a time beside a rail: any section is a few presses away instead of a
        // long scroll through every card, and the visible card fits the screen.
        var selectedSection by rememberSaveable(state.accountBoundaryEpoch) { mutableStateOf(TvSettingsSections.first()) }
        val sectionContentRequester = remember { FocusRequester() }
        Row(
            Modifier
                .fillMaxSize()
                .padding(start = TvScreenGutter, end = TvScreenGutter, top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            TvSettingsSectionRail(
                selected = selectedSection,
                onSelect = { selectedSection = it },
                contentRequester = sectionContentRequester,
                modifier = Modifier.width(232.dp),
            )
            key(selectedSection) {
                CompositionLocalProvider(LocalVisibleSettingsSection provides selectedSection) {
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 48.dp)
                            .focusRequester(sectionContentRequester)
                            .focusGroup()
                            .testTag(SettingsTestTags.SectionContent),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        settingsGroups()
                    }
                }
            }
        }
    } else {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = utilityScreenHorizontalPadding(deviceClass),
                    end = utilityScreenHorizontalPadding(deviceClass),
                    bottom = 48.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ContextScreenDescription("Playback, privacy, guide, and diagnostics")
            settingsGroups()
        }
    }
    val activePinDialog = pinDialogMode
    if (activePinDialog != null) {
        val dialogSession = pinDialogSession
        key(activePinDialog) {
            val title: String
            val label: String
            val confirmText: String
            when (activePinDialog) {
                ParentalPinDialogMode.VerifyChange -> {
                    title = "Verify current PIN"
                    label = "Current parental PIN"
                    confirmText = "Continue"
                }
                ParentalPinDialogMode.EnterNew -> {
                    title = if (pinDialogHasPin) "New parental PIN" else "Set parental PIN"
                    label = "4-8 digits"
                    confirmText = "Continue"
                }
                ParentalPinDialogMode.ConfirmNew -> {
                    title = "Confirm new PIN"
                    label = "Re-enter new PIN"
                    confirmText = "Save"
                }
                ParentalPinDialogMode.VerifyRemove -> {
                    title = "Verify current PIN"
                    label = "Current parental PIN"
                    confirmText = "Remove"
                }
            }
            PinEntryDialog(
                title = title,
                label = label,
                confirmText = confirmText,
                submitting = pinSubmitting,
                errorMessage = pinError,
                onConfirm = onConfirm@{ pin ->
                    if (pinSubmitting || pinDialogSession != dialogSession || pinDialogMode != activePinDialog) return@onConfirm
                    val requestId = ++pinRequestId
                    fun ownsRequest() = pinDialogSession == dialogSession && pinRequestId == requestId &&
                        pinDialogMode == activePinDialog && pinSubmitting
                    pinError = null
                    when (activePinDialog) {
                        ParentalPinDialogMode.VerifyChange -> {
                            pinSubmitting = true
                            pinOperations.verify(pin) complete@{ valid ->
                                if (!ownsRequest()) return@complete
                                pinSubmitting = false
                                if (valid) {
                                    currentPin = pin
                                    pinDialogMode = ParentalPinDialogMode.EnterNew
                                } else {
                                    pinError = "Incorrect current PIN"
                                }
                            }
                        }
                        ParentalPinDialogMode.EnterNew -> {
                            pendingNewPin = pin
                            pinDialogMode = ParentalPinDialogMode.ConfirmNew
                        }
                        ParentalPinDialogMode.ConfirmNew -> {
                            val newPin = pendingNewPin
                            if (newPin == null || pin != newPin) {
                                pinError = "PINs do not match"
                            } else {
                                pinSubmitting = true
                                pinOperations.save(currentPin, newPin) complete@{ saved ->
                                    hasParentalPin = pinOperations.hasPin()
                                    if (!ownsRequest()) return@complete
                                    pinSubmitting = false
                                    if (saved) {
                                        closePinDialog()
                                    } else {
                                        pinError = "PIN was not saved"
                                    }
                                }
                            }
                        }
                        ParentalPinDialogMode.VerifyRemove -> {
                            pinSubmitting = true
                            pinOperations.remove(pin) complete@{ removed ->
                                hasParentalPin = pinOperations.hasPin()
                                if (!ownsRequest()) return@complete
                                pinSubmitting = false
                                if (removed) {
                                    closePinDialog()
                                } else {
                                    pinError = "Incorrect current PIN"
                                }
                            }
                        }
                    }
                },
                onDismiss = ::closePinDialog,
            )
        }
    }
}

@Composable
private fun AccountSettingsGroup() {
    val context = LocalContext.current
    if (!context.resources.getBoolean(dev.mohamed.openiptv.R.bool.openiptv_account_enabled)) return
    val appContext = context.applicationContext
    val session = remember(appContext) {
        runCatching { AccountSession.get(appContext) }.getOrNull()
    }
    val accountState = if (session != null) {
        session.state.collectAsStateWithLifecycle().value
    } else {
        null
    }
    LaunchedEffect(session) {
        if (session != null) runCatching { session.initialize() }
    }

    val status = accountSettingsStatus(accountState)
    val actionLabel = when (accountState) {
        AccountState.Welcome -> "Sign in"
        is AccountState.DeviceCode -> "Continue setup"
        is AccountState.NeedsProvider -> "Set up or sign out"
        is AccountState.Ready -> "Manage or sign out"
        is AccountState.Error -> "Review account"
        AccountState.Loading, null -> "Open account"
    }
    val actionModifier = if (LocalAppDeviceClass.current == AppDeviceClass.Phone) {
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
    } else {
        Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
    }

    val viewerState = collectViewerState(session)
    var viewerDialog by remember { mutableStateOf(false) }
    SettingsGroup("OpenIPTV account") {
        Text(
            status,
            modifier = Modifier
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    stateDescription = status
                }
                .testTag(SettingsTestTags.AccountStatus),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FilledTonalButton(
            onClick = { AccountOnboardingLauncher.launch(context) },
            enabled = session != null,
            modifier = actionModifier.testTag(SettingsTestTags.AccountAction),
        ) {
            Text(actionLabel)
        }
        if (accountSyncNeedsAction(accountState)) {
            OutlinedButton(
                onClick = { session?.refreshProviderSetup() },
                enabled = session != null,
                modifier = actionModifier.testTag(SettingsTestTags.AccountRetry),
            ) {
                Text("Sync now")
            }
        }
        if (viewerState.available && session != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.testTag(ViewerProfileTestTags.SettingsStatus),
            ) {
                ViewerAvatar(viewerState.active, size = 32.dp)
                Text(
                    "Watching as ${viewerState.active.displayLabel()}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = { viewerDialog = true },
                modifier = actionModifier.testTag(ViewerProfileTestTags.SettingsAction),
            ) {
                Text("Switch viewer")
            }
            if (viewerDialog) ViewerProfilesDialog(session, onDismiss = { viewerDialog = false })
        }
    }
}

/** The account card's status: who is signed in and whether providers are ready. Sync is mentioned only when it is not done. */
internal fun accountSettingsStatus(state: AccountState?): String = when (state) {
    AccountState.Loading -> "Checking your account…"
    AccountState.Welcome -> "Not signed in. Providers saved on this device still work."
    is AccountState.DeviceCode -> "Finish signing in on your phone."
    is AccountState.NeedsProvider -> listOfNotNull(
        state.accountName?.takeIf(String::isNotBlank)?.let { "Signed in as $it." },
        when (state.localProviderCount) {
            0 -> "Add a provider to your account to start watching."
            1 -> "Your provider saved on this device still works."
            else -> "Your ${state.localProviderCount} providers saved on this device still work."
        },
        when {
            state.synchronization.needsAttention -> "Sync needs attention."
            state.synchronization.queuedTotal > 0 -> "Some changes are still syncing."
            else -> null
        },
    ).joinToString(" ")
    is AccountState.Ready -> listOfNotNull(
        state.accountName?.takeIf(String::isNotBlank)?.let { "Signed in as $it." } ?: "Signed in.",
        // Already says when a provider or watch progress couldn't sync.
        dev.mohamed.openiptv.account.readyProviderSummary(state.providerCount, state.synchronization),
        "Some changes are still syncing.".takeIf {
            !state.synchronization.needsAttention && state.synchronization.queuedTotal > 0
        },
    ).joinToString(" ")
    is AccountState.Error -> "${state.title.trimEnd('.')}. Providers saved on this device still work."
    null -> "Account sign-in isn't available. Providers saved on this device still work."
}

/** Sync now is offered only while account sync has failed or still has work waiting. */
internal fun accountSyncNeedsAction(state: AccountState?): Boolean {
    val synchronization = when (state) {
        is AccountState.NeedsProvider -> state.synchronization
        is AccountState.Ready -> state.synchronization
        else -> return false
    }
    return synchronization.needsAttention || synchronization.queuedTotal > 0
}

@Composable
internal fun SubtitleProviderSettings(
    configuration: SubtitleConfigurationStatus?,
    apiKey: String,
    onApiKeyChange: (String) -> Unit,
    username: String,
    onUsernameChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    loading: Boolean,
    errorMessage: String?,
    onSave: () -> Unit,
    onRemove: () -> Unit,
    /** Only a save says "Saving…"; [loading] also covers reading and removing the credentials. */
    saving: Boolean = false,
) {
    val deviceClass = LocalAppDeviceClass.current
    var confirmRemove by remember { mutableStateOf(false) }
    val configured = configuration?.configured == true
    val keepsSavedAccount = configuration?.accountConfigured == true &&
        username.trim() == configuration.username
    val accountInputValid = when {
        username.isBlank() -> password.isBlank()
        password.isNotBlank() -> true
        else -> keepsSavedAccount
    }
    val saveEnabled = !loading && (configured || apiKey.isNotBlank()) && accountInputValid
    val statusText = when {
        configuration == null && loading -> "Checking OpenSubtitles configuration…"
        configured && configuration.accountConfigured -> "Configured with an API key and account login"
        configured -> "Configured with an API key"
        else -> "Not configured"
    }

    Text(
        "Search OpenSubtitles for movies and TV episodes that do not include subtitles.",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        statusText,
        modifier = Modifier
            .semantics {
                liveRegion = LiveRegionMode.Polite
                stateDescription = statusText
            }
            .testTag(SettingsTestTags.SubtitleProviderStatus),
        fontWeight = FontWeight.SemiBold,
    )
    if (loading) {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Updating OpenSubtitles configuration" }
                .testTag(SettingsTestTags.SubtitleProviderLoading),
        )
    }
    if (errorMessage != null) {
        Text(
            errorMessage,
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    liveRegion = LiveRegionMode.Assertive
                    error(errorMessage)
                }
                .testTag(SettingsTestTags.SubtitleProviderError),
            color = MaterialTheme.colorScheme.error,
        )
    }
    ProviderField(
        value = apiKey,
        onValueChange = onApiKeyChange,
        label = "OpenSubtitles API key",
        placeholder = if (configured) "Saved — leave blank to keep it" else "Paste your API key",
        secret = true,
        fieldKey = SettingsTestTags.SubtitleProviderApiKey,
    )
    ProviderField(
        value = username,
        onValueChange = onUsernameChange,
        label = "OpenSubtitles username (optional)",
        placeholder = "Adds your account download allowance",
        fieldKey = SettingsTestTags.SubtitleProviderUsername,
    )
    ProviderField(
        value = password,
        onValueChange = onPasswordChange,
        label = "OpenSubtitles password (optional)",
        placeholder = if (keepsSavedAccount) "Saved — leave blank to keep it" else "Required when a username is entered",
        secret = true,
        fieldKey = SettingsTestTags.SubtitleProviderPassword,
    )
    Text(
        "The API key and password are encrypted with Android Keystore and are never included in diagnostics.",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
    if (!accountInputValid) {
        Text(
            if (username.isBlank()) "Enter a username to use this password." else "Enter the account password.",
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
    }

    val saveButton: @Composable (Modifier) -> Unit = { modifier ->
        Button(
            onClick = onSave,
            enabled = saveEnabled,
            modifier = modifier.testTag(SettingsTestTags.SubtitleProviderSave),
        ) {
            if (saving) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp))
            }
            Text(if (saving) "Saving…" else "Save credentials", Modifier.padding(start = 8.dp))
        }
    }
    val removeButton: @Composable (Modifier) -> Unit = { modifier ->
        OutlinedButton(
            onClick = { confirmRemove = true },
            enabled = !loading,
            modifier = modifier.testTag(SettingsTestTags.SubtitleProviderRemove),
        ) {
            Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp))
            Text("Remove", Modifier.padding(start = 8.dp))
        }
    }
    if (deviceClass == AppDeviceClass.Phone) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            saveButton(Modifier.fillMaxWidth().heightIn(min = 52.dp))
            if (configured) removeButton(Modifier.fillMaxWidth().heightIn(min = 52.dp))
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            saveButton(Modifier)
            if (configured) removeButton(Modifier)
        }
    }

    if (confirmRemove) {
        val cancelFocusRequester = remember { FocusRequester() }
        val dialogActionModifier = if (deviceClass.isTelevision) Modifier.heightIn(min = 48.dp) else Modifier
        RouteModalActiveEffect()
        LaunchedEffect(Unit) {
            runCatching { cancelFocusRequester.requestFocus() }
        }
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            containerColor = if (deviceClass.isTelevision) MaterialTheme.colorScheme.surface else AlertDialogDefaults.containerColor,
            modifier = Modifier
                .consumeTvModalEscapingKeys(onBack = { confirmRemove = false })
                .testTag(SettingsTestTags.SubtitleProviderRemoveDialog),
            title = { Text("Remove OpenSubtitles credentials?") },
            text = { Text("Online subtitle search will stop working until an API key is saved again.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = false
                        onRemove()
                    },
                    modifier = dialogActionModifier.televisionActionFocusOutline().testTag(SettingsTestTags.SubtitleProviderRemoveConfirm),
                ) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRemove = false },
                    modifier = dialogActionModifier
                        .focusRequester(cancelFocusRequester)
                        .televisionActionFocusOutline()
                        .testTag(SettingsTestTags.SubtitleProviderRemoveCancel),
                ) {
                    Text("Keep credentials")
                }
            },
        )
    }
}

@Composable
internal fun ParentalPinActions(
    hasParentalPin: Boolean,
    onSetOrChangePin: () -> Unit,
    onRemovePin: () -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    var confirmRemove by remember { mutableStateOf(false) }
    val setOrChangeText = if (hasParentalPin) "Change PIN" else "Set PIN"
    val actionSpacing = Arrangement.spacedBy(10.dp)
    if (deviceClass == AppDeviceClass.Phone) {
        Column(verticalArrangement = actionSpacing) {
            FilledTonalButton(
                onClick = onSetOrChangePin,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(SettingsTestTags.ChangePinAction),
            ) {
                Text(setOrChangeText)
            }
            if (hasParentalPin) {
                OutlinedButton(
                    onClick = { confirmRemove = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(SettingsTestTags.RemovePinAction),
                ) {
                    Text("Remove PIN")
                }
            }
        }
    } else {
        Row(horizontalArrangement = actionSpacing) {
            FilledTonalButton(onClick = onSetOrChangePin,
                modifier = Modifier.televisionActionFocusOutline().testTag(SettingsTestTags.ChangePinAction)) {
                Text(setOrChangeText)
            }
            if (hasParentalPin) {
                OutlinedButton(onClick = { confirmRemove = true },
                    modifier = Modifier.televisionActionFocusOutline().testTag(SettingsTestTags.RemovePinAction)) {
                    Text("Remove PIN")
                }
            }
        }
    }
    if (confirmRemove) {
        val cancelFocusRequester = remember { FocusRequester() }
        RouteModalActiveEffect()
        LaunchedEffect(Unit) {
            runCatching { cancelFocusRequester.requestFocus() }
        }
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            modifier = Modifier
                .consumeTvModalEscapingKeys(onBack = { confirmRemove = false })
                .testTag(SettingsTestTags.RemovePinDialog),
            title = { Text("Remove parental PIN?") },
            text = { Text("Protected content will no longer ask for a PIN on this device.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = false
                        onRemovePin()
                    },
                    modifier = Modifier.televisionActionFocusOutline().testTag(SettingsTestTags.RemovePinConfirm),
                ) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRemove = false },
                    modifier = Modifier
                        .televisionActionFocusOutline()
                        .focusRequester(cancelFocusRequester)
                        .testTag(SettingsTestTags.RemovePinCancel),
                ) {
                    Text("Keep PIN")
                }
            },
        )
    }
}

@Composable
private fun ContextScreenDescription(
    text: String,
    compact: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = if (compact) 2.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyLarge,
            maxLines = if (compact) 1 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
        action?.invoke()
    }
}

internal const val SKIPDB_ATTRIBUTION_NOTICE = "Skip intro and credits markers: SkipDB contributors, ODbL 1.0."

/**
 * Group titles in screen order; the TV rail shows one group at a time, so a group missing here
 * never shows on TV. Appearance is phone-only.
 */
internal val TvSettingsSections = listOf(
    "Playback", "Subtitles", "Startup", "Guide", "Sports",
    "Parental controls", "Diagnostics", "OpenIPTV account", "About",
)

internal fun tvSettingsSectionLabel(section: String): String = when (section) {
    "OpenIPTV account" -> "Account"
    else -> section
}

/** Diagnostics' catalog counts, keyed as the database reports them, in the order shown. */
private val DiagnosticsCountLabels = mapOf(
    "live" to "Live channels",
    "movie" to "Movies",
    "series" to "Series",
    "episode" to "Episodes",
    "programs" to "Guide listings",
)

private val LocalVisibleSettingsSection = staticCompositionLocalOf<String?> { null }

@Composable
private fun TvSettingsSectionRail(
    selected: String,
    onSelect: (String) -> Unit,
    contentRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val requesters = remember { TvSettingsSections.associateWith { FocusRequester() } }
    Column(
        modifier
            .fillMaxHeight()
            .verticalScroll(rememberScrollState())
            .focusProperties {
                // Coming back from the content lands on the open section, not the nearest row.
                onEnter = {
                    if (requestedFocusDirection != FocusDirection.Enter) {
                        requesters.getValue(selected).requestFocus()
                    }
                }
            }
            .focusGroup()
            .testTag(SettingsTestTags.SectionRail),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TvSettingsSections.forEach { section ->
            key(section) {
                val isSelected = section == selected
                var focused by remember { mutableStateOf(false) }
                Surface(
                    onClick = {
                        onSelect(section)
                        runCatching { contentRequester.requestFocus() }
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = when {
                        focused -> MaterialTheme.colorScheme.surfaceVariant
                        isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = .55f)
                        else -> Color.Transparent
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .focusRequester(requesters.getValue(section))
                        // Right enters the open section at its first control, not the nearest row.
                        .focusProperties { right = contentRequester }
                        .then(if (isSelected) Modifier.contentFocusTarget() else Modifier)
                        .onFocusChanged { state ->
                            focused = state.isFocused
                            if (state.isFocused && !isSelected) onSelect(section)
                        }
                        .televisionActionFocusOutline(radius = 10.dp)
                        .semantics { this.selected = isSelected }
                        .testTag(SettingsTestTags.section(section)),
                ) {
                    Row(
                        Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(width = 3.dp, height = 18.dp)
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    RoundedCornerShape(2.dp),
                                ),
                        )
                        Text(
                            tvSettingsSectionLabel(section),
                            modifier = Modifier.padding(start = 12.dp),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected || focused) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    val visibleSection = LocalVisibleSettingsSection.current
    if (visibleSection != null && visibleSection != title) return
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            HorizontalDivider()
            content()
        }
    }
}

@Composable
internal fun ToggleSetting(
    title: String,
    description: String?,
    checked: Boolean,
    switchModifier: Modifier = Modifier,
    onChecked: (Boolean) -> Unit,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    var focused by remember { mutableStateOf(false) }
    val focusShape = MaterialTheme.shapes.small
    Row(
        Modifier
            .fillMaxWidth()
            .then(switchModifier)
            .heightIn(min = 48.dp)
            .then(
                if (television) {
                    Modifier
                        .onFocusChanged { focused = it.isFocused }
                        .background(
                            if (focused) MaterialTheme.colorScheme.onSurface.copy(alpha = .08f) else Color.Transparent,
                            focusShape,
                        )
                        .border(
                            TelevisionFocusBorderWidth,
                            if (focused) tvFocusRingColor() else Color.Transparent,
                            focusShape,
                        )
                } else {
                    Modifier
                },
            )
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onChecked,
            )
            .padding(horizontal = if (television) 12.dp else 0.dp, vertical = if (television) 6.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            description?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun EnumSetting(
    title: String,
    current: String,
    values: List<String>,
    currentDescription: String? = null,
    focusSelectedOnContentRequest: Boolean = false,
    selectedFocusRequester: FocusRequester? = null,
    onSelect: (String) -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    if (deviceClass.isTelevision) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            if (!currentDescription.isNullOrBlank()) {
                Text(
                    currentDescription,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .focusGroup()
                    .testTag(SettingsTestTags.enumRow(title)),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                values.forEach { value ->
                    FilterChip(
                        selected = value == current,
                        onClick = { onSelect(value) },
                        modifier = Modifier
                            .contentFocusTarget(focusSelectedOnContentRequest && value == current)
                            .then(
                                if (selectedFocusRequester != null && value == current) {
                                    Modifier.focusRequester(selectedFocusRequester)
                                } else {
                                    Modifier
                                },
                            )
                            .televisionActionFocusOutline(radius = 8.dp)
                            .testTag(SettingsTestTags.enumOption(title, value)),
                        label = { Text(value) },
                        leadingIcon = if (value == current) {
                            { Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp)) }
                        } else {
                            null
                        },
                    )
                }
            }
        }
        return
    }
    var expanded by remember { mutableStateOf(false) }
    RouteModalActiveEffect(expanded)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            if (!currentDescription.isNullOrBlank()) {
                Text(
                    currentDescription,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.semantics {
                    contentDescription = title
                    stateDescription = current
                },
            ) {
                Text(current)
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.consumeTvModalEscapingKeys(onBack = { expanded = false }),
            ) {
                values.forEach { value ->
                    AppMenuItem(text = { Text(value) }, onClick = { expanded = false; onSelect(value) })
                }
            }
        }
    }
}

internal fun String.settingsTagSegment(): String =
    lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')

private fun parseHeaders(raw: String): Map<String, String> = raw.lineSequence().mapNotNull { line ->
    val separator = line.indexOf(':')
    if (separator <= 0) null else line.substring(0, separator).trim().takeIf(String::isNotBlank)?.let { key ->
        key to line.substring(separator + 1).trim()
    }
}.toMap()

internal fun ContentType.displayName(): String = when (this) {
    ContentType.LIVE -> "Live TV"
    ContentType.MOVIE -> "Movies"
    ContentType.SERIES -> "Series"
    ContentType.EPISODE -> "Episodes"
}

private fun ProviderType.icon() = when (this) {
    ProviderType.XTREAM -> Icons.Rounded.LiveTv
    ProviderType.M3U -> Icons.Rounded.Movie
    ProviderType.STALKER -> Icons.Rounded.Tv
    ProviderType.JELLYFIN -> Icons.Rounded.VideoLibrary
    ProviderType.CATALOG_SERVER -> Icons.Rounded.Sync
}

internal fun MediaEntry.metadataLine(): String = buildList {
    year?.let { add(it.toString()) }
    displayGenres(genre, limit = 3).takeIf(String::isNotBlank)?.let(::add)
    rating?.let { add("★ ${String.format(Locale.US, "%.1f", it)}") }
    durationMs?.let { add(formatDuration(it)) }
    if (isLive && hasCatchup) add("Catch-up ${catchupDays.takeIf { it > 0 }?.let { countLabel(it, "day") } ?: "available"}")
}.joinToString(" · ").ifBlank { type.displayName() }

private fun RecordingStatus.displayName(): String = name.lowercase().replaceFirstChar { it.uppercase() }
private fun RecordingStatus.statusIcon() = when (this) {
    RecordingStatus.SCHEDULED -> Icons.Rounded.Schedule
    RecordingStatus.RECORDING -> Icons.Rounded.Tv
    RecordingStatus.FINALIZING -> Icons.Rounded.Tv
    RecordingStatus.COMPLETED -> Icons.Rounded.CheckCircle
    RecordingStatus.PARTIAL -> Icons.Rounded.CheckCircle
    RecordingStatus.FAILED -> Icons.Rounded.Error
    RecordingStatus.CANCELLED -> Icons.Rounded.Stop
}

@Composable
private fun RecordingStatus.statusColor(): Color = when (this) {
    RecordingStatus.SCHEDULED -> MaterialTheme.colorScheme.primary
    RecordingStatus.RECORDING -> MaterialTheme.colorScheme.tertiary
    RecordingStatus.FINALIZING -> MaterialTheme.colorScheme.tertiary
    RecordingStatus.COMPLETED -> MaterialTheme.colorScheme.primary
    RecordingStatus.PARTIAL -> MaterialTheme.colorScheme.tertiary
    RecordingStatus.FAILED -> MaterialTheme.colorScheme.error
    RecordingStatus.CANCELLED -> MaterialTheme.colorScheme.outline
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1_024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1_024 && unit < units.lastIndex) { value /= 1_024; unit++ }
    return String.format(Locale.US, "%.1f %s", value, units[unit.coerceAtLeast(0)])
}
