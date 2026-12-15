package dev.mohamed.openiptv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.runtime.State
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Source
import androidx.compose.material.icons.rounded.SportsSoccer
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.ViewTimeline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mohamed.openiptv.BuildConfig
import dev.mohamed.openiptv.account.ViewerProfile
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.ProviderProfile
import kotlinx.coroutines.delay
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion

private data class NavItem(val label: String, val icon: ImageVector, val route: AppRoute)

internal object TopBarTestTags {
    const val AddProviderAction = "top-bar-add-provider"
    const val MoreAction = "top-bar-more"
    const val MoreMenu = "top-bar-more-menu"
    const val ProviderMenu = "top-bar-provider-menu"
    const val ProviderSelector = "top-bar-provider-selector"
    const val SearchAction = "top-bar-search"
    const val ContextTitle = "top-bar-context-title"
}

internal object SideNavigationTestTags {
    fun item(label: String) = "side-navigation-${label.lowercase().replace(' ', '-')}"
}

internal object TelevisionNavigationTestTags {
    const val Bar = "television-navigation"
    fun item(label: String) = "television-navigation-${label.lowercase().replace(' ', '-')}"
    fun focusIndicator(label: String) = "${item(label)}-focus-indicator"
}

internal object StartupTestTags {
    const val Error = "startup-error"
    const val Retry = "startup-retry"
}

internal val LocalTvShellContentTopInset = staticCompositionLocalOf { 0.dp }

internal fun topBarProviderMenuMaxWidth(deviceClass: AppDeviceClass) =
    when (deviceClass) {
        AppDeviceClass.Television -> 420.dp
        AppDeviceClass.Wide -> 360.dp
        AppDeviceClass.Phone -> 300.dp
    }

private val primaryNav = listOf(
    NavItem("Home", Icons.Rounded.Home, AppRoute.Home),
    NavItem("Live TV", Icons.Rounded.LiveTv, AppRoute.Library(ContentType.LIVE)),
    NavItem("Sports", Icons.Rounded.SportsSoccer, AppRoute.Sports),
    NavItem("Movies", Icons.Rounded.Movie, AppRoute.Library(ContentType.MOVIE)),
    NavItem("Series", Icons.Rounded.VideoLibrary, AppRoute.Library(ContentType.SERIES)),
)

private val secondaryNav = listOf(
    NavItem("Guide", Icons.Rounded.ViewTimeline, AppRoute.Guide),
    NavItem("Search", Icons.Rounded.Search, AppRoute.Search),
    NavItem("Favorites", Icons.Rounded.Favorite, AppRoute.Favorites),
    NavItem("Recordings", Icons.Rounded.Tv, AppRoute.Recordings),
)

private val mainNav = primaryNav + secondaryNav

private val compactMainNav = primaryNav

internal fun shouldShowCompactNavigation(route: AppRoute): Boolean =
    route !is AppRoute.ProviderEditor && route !is AppRoute.Details && route !is AppRoute.SearchEditions

/**
 * Back to a screen hands focus to its content. A tab opened from the bar is not a return: walking
 * the tabs from Search to Live TV or Sports keeps focus on the tab.
 */
internal fun shouldRequestContentFocusAfterRouteRestore(
    previousRoute: AppRoute?,
    restoredRoute: AppRoute,
    deviceClass: AppDeviceClass,
    openedFromNavigation: Boolean = false,
): Boolean =
    deviceClass.isTelevision && !openedFromNavigation && (
        (previousRoute is AppRoute.ProviderEditor && restoredRoute == AppRoute.Providers) ||
            (
                previousRoute == AppRoute.Search && (
                    restoredRoute == AppRoute.Sports || restoredRoute == AppRoute.Home ||
                        restoredRoute == AppRoute.Library(ContentType.LIVE)
                    )
                )
        )

internal fun contextualTopBarTitle(state: AppUiState): String? =
    when (val route = state.route) {
        is AppRoute.ProviderEditor -> if (route.providerId == null) "Add provider" else "Edit provider"
        is AppRoute.Details -> state.details.entry?.name ?: "Details"
        is AppRoute.SearchEditions -> "Available versions"
        AppRoute.Providers -> "Providers"
        AppRoute.Settings -> "Settings"
        else -> null
    }

internal fun shouldShowSoftBackAffordance(
    canGoBack: Boolean,
    deviceClass: AppDeviceClass,
): Boolean = canGoBack && !deviceClass.isTelevision

internal enum class OneShotTvKeyDisposition {
    Invoke,
    Consume,
    Ignore,
}

internal fun oneShotTvKeyDisposition(action: Int, repeatCount: Int): OneShotTvKeyDisposition =
    when {
        action != android.view.KeyEvent.ACTION_DOWN -> OneShotTvKeyDisposition.Ignore
        repeatCount > 0 -> OneShotTvKeyDisposition.Consume
        else -> OneShotTvKeyDisposition.Invoke
    }

private const val TELEVISION_NAVIGATION_DIMMED_ALPHA = .72f
private const val TELEVISION_NAVIGATION_REVEAL_MILLIS = 1_800L

internal fun televisionNavigationTargetAlpha(
    autoDim: Boolean,
    containsFocus: Boolean,
    transientlyRevealed: Boolean,
    menuVisible: Boolean,
): Float = if (!autoDim || containsFocus || transientlyRevealed || menuVisible) {
    1f
} else {
    TELEVISION_NAVIGATION_DIMMED_ALPHA
}

internal fun shouldRevealTelevisionNavigation(
    key: Key,
    action: Int,
    repeatCount: Int,
    overlayNavigation: Boolean,
    modalActive: Boolean,
): Boolean =
    overlayNavigation &&
        !modalActive &&
        key == Key.DirectionUp &&
        oneShotTvKeyDisposition(action, repeatCount) == OneShotTvKeyDisposition.Invoke

@Composable
internal fun OpenIptvApp(
    viewModel: AppViewModel,
    inPictureInPicture: Boolean,
    pictureInPictureAvailable: Boolean = true,
    enterPictureInPicture: () -> Unit,
    openCurrentExternally: () -> Boolean = { viewModel.openCurrentExternally() },
    requestNotificationPermissionForRecording: () -> Unit = {},
    deviceClassOverride: AppDeviceClass? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val deviceClass = deviceClassOverride ?: rememberAppDeviceClass()
    OpenIptvTheme(state.settings.darkTheme, state.settings.dynamicColors, television = deviceClass.isTelevision) {
        val navFocusRequester = remember { FocusRequester() }
        var initialNavigationFocusRequested by remember(deviceClass) { mutableStateOf(false) }
        var contentFocusSignal by remember { mutableIntStateOf(0) }
        var televisionNavigationRevealSignal by remember { mutableIntStateOf(0) }
        var televisionNavigationDimSignal by remember { mutableIntStateOf(0) }
        var pendingNavigationContentFocusRoute by remember { mutableStateOf<AppRoute?>(null) }
        val browseJourneyState = remember { BrowseJourneyState() }
        val browsePreparationCache = rememberTvBrowsePreparationCache(
            state.accountBoundaryEpoch,
            lockedContentVisible = !state.settings.adultContentHidden || state.parentalUnlocked,
        )
        val journeyStateHolder = rememberSaveableStateHolder()
        var previousJourneyRoute by remember { mutableStateOf<AppRoute?>(null) }
        val pendingBrowseRestoreKeys = remember { mutableSetOf<String>() }
        val retainedDetailsJourneyKeys = remember { mutableSetOf<String>() }
        val snackbar = remember { SnackbarHostState() }
        // The route the tab bar (or a remote shortcut) last opened; it is not a Back restore.
        var routeOpenedFromNavigation by remember { mutableStateOf<AppRoute?>(null) }
        val navigateRoot: (AppRoute) -> Unit = { route ->
            // Explicit root navigation supersedes a Back restore that has not attached yet.
            // Clear the shell's child intent as well so the route effect cannot re-arm it.
            browseJourneyState.cancelFocusRestoresForRootNavigation(viewModel.state.value.route, route)
            pendingBrowseRestoreKeys.clear()
            pendingNavigationContentFocusRoute = null
            routeOpenedFromNavigation = route
            viewModel.navigateRoot(route)
        }
        val requestRouteContentFocus: () -> Unit = {
            val journeyKey = state.route.browseJourneyKey()
            // Down/Right from navigation is an explicit request for the route's visible entry
            // target. Exact-card restoration is reserved for Back from Details/Player. Letting a
            // remembered off-screen card consume this signal creates a focus trap while shelves
            // are refreshing.
            journeyKey?.let(browseJourneyState::cancelFocusRestore)
            contentFocusSignal++
        }
        LaunchedEffect(state.message?.id) {
            state.message?.let { message ->
                val result = snackbar.showSnackbar(
                    message = message.text,
                    actionLabel = message.actionLabel,
                    withDismissAction = message.actionLabel != null,
                    duration = if (message.actionLabel == null) SnackbarDuration.Short else SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    message.actionToken?.let(viewModel::undoFeedAction)
                }
                viewModel.clearMessage(message.id)
            }
        }
        LaunchedEffect(state.route, pendingNavigationContentFocusRoute, deviceClass) {
            val pendingRoute = pendingNavigationContentFocusRoute ?: return@LaunchedEffect
            if (shouldRequestShortcutContentFocus(pendingRoute, state.route, deviceClass)) {
                requestRouteContentFocus()
                pendingNavigationContentFocusRoute = null
            }
        }
        LaunchedEffect(state.route, deviceClass.isTelevision) {
            val previousRoute = previousJourneyRoute
            val openedFromNavigation = routeOpenedFromNavigation == state.route
            routeOpenedFromNavigation = null
            if (shouldRequestContentFocusAfterRouteRestore(previousRoute, state.route, deviceClass, openedFromNavigation)) {
                contentFocusSignal++
            }
            val previousBrowseKey = previousRoute?.browseJourneyKey()
            if (deviceClass.isTelevision && previousBrowseKey != null && state.route.isBrowseJourneyChild()) {
                // Each parent retains its own target through Search -> versions -> Details.
                pendingBrowseRestoreKeys += previousBrowseKey
            }
            if (deviceClass.isTelevision && previousRoute is AppRoute.Details &&
                (state.route == AppRoute.Player || state.route is AppRoute.Details)
            ) {
                previousRoute.detailsJourneyKey()?.let(browseJourneyState::requestFocusRestore)
            }
            val currentBrowseKey = state.route.browseJourneyKey()
            if (deviceClass.isTelevision && state.route is AppRoute.SearchEditions && previousRoute == AppRoute.Search) {
                // Reopening the same title retains its list position and selected version.
                currentBrowseKey?.let(browseJourneyState::requestFocusRestore)
            }
            if (deviceClass.isTelevision && currentBrowseKey != null && previousRoute?.isBrowseJourneyChild() == true) {
                if (pendingBrowseRestoreKeys.remove(currentBrowseKey)) {
                    browseJourneyState.requestFocusRestore(currentBrowseKey)
                }
            }
            if (!state.route.isBrowseJourneyChild()) pendingBrowseRestoreKeys.clear()
            previousJourneyRoute = state.route
        }
        LaunchedEffect(state.route) {
            val activeDetailsKeys = viewModel.detailsMediaIdsInBackStack().map { "details:$it" }.toSet()
            val discardedKeys = retainedDetailsJourneyKeys - activeDetailsKeys
            discardedKeys.forEach { routeKey ->
                journeyStateHolder.removeState(routeKey)
                browseJourneyState.forgetRoute(routeKey)
            }
            retainedDetailsJourneyKeys.removeAll(discardedKeys)
            state.route.detailsJourneyKey()?.let(retainedDetailsJourneyKeys::add)
        }
        when (val startup = state.startup) {
            StartupState.Loading -> {
                LoadingPane("Opening library")
                return@OpenIptvTheme
            }
            is StartupState.Failed -> {
                StartupFailurePane(
                    message = startup.message,
                    requestInitialFocus = deviceClass.isTelevision,
                    onRetry = viewModel::retryStartup,
                )
                return@OpenIptvTheme
            }
            StartupState.Ready -> Unit
        }
        LaunchedEffect(state.route, deviceClass.usesSideNavigation) {
            val shellVisible = state.route != AppRoute.Player && state.route != AppRoute.MultiView
            if (!deviceClass.usesSideNavigation || !shellVisible || initialNavigationFocusRequested) {
                return@LaunchedEffect
            }
            repeat(3) {
                withFrameNanos { }
                if (runCatching { navFocusRequester.requestFocus() }.getOrDefault(false)) {
                    initialNavigationFocusRequested = true
                    return@LaunchedEffect
                }
            }
        }
        val routeModalState = remember { RouteModalState() }
        val onRouteModalActiveChange: (Boolean) -> Unit = remember(routeModalState) {
            routeModalState::onModalActiveChange
        }
        CompositionLocalProvider(
            LocalAppDeviceClass provides deviceClass,
            LocalTelevisionNavigationFocusRequester provides
                navFocusRequester.takeIf { deviceClass.isTelevision },
            LocalContentFocusSignal provides contentFocusSignal,
            LocalRouteModalActive provides onRouteModalActiveChange,
            LocalRouteModalState provides routeModalState,
            LocalBrowseJourneyState provides browseJourneyState,
        ) {
            LaunchViewerPicker(
                route = state.route,
                boundaryEpoch = state.accountBoundaryEpoch,
                homeReady = rememberViewerHomeReady(state, deviceClass.isTelevision),
                onSwitched = { navigateRoot(AppRoute.Home) },
            )
            SportsAlertHost(state.sportsAlert, viewModel, deviceClass.isTelevision)
            MatchCenterHost(state, viewModel)
            when (state.route) {
                AppRoute.Player -> {
                    Box(
                        Modifier.fillMaxSize().onPreviewKeyEvent { event ->
                            handleSportsAlertKey(event, state.sportsAlert, viewModel::acceptSportsAlert, viewModel::dismissSportsAlert)
                        },
                    ) {
                        PlayerScreen(
                            state = state,
                            viewModel = viewModel,
                            inPictureInPicture = inPictureInPicture,
                            pictureInPictureAvailable = pictureInPictureAvailable,
                            enterPictureInPicture = enterPictureInPicture,
                            openCurrentExternally = openCurrentExternally,
                            onClose = viewModel::closePlayer,
                            onRecordIntent = requestNotificationPermissionForRecording,
                        )
                        SnackbarHost(
                            snackbar,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp),
                        )
                    }
                    ParentalPinDialog(state,
                        { pin -> viewModel.submitParentalPin(pin, state.parentalPromptRequestId, state.accountBoundaryEpoch) },
                        { viewModel.dismissParentalPrompt(state.parentalPromptRequestId, state.accountBoundaryEpoch) })
                    return@CompositionLocalProvider
                }
                AppRoute.MultiView -> {
                    Box(Modifier.fillMaxSize()) {
                        MultiViewScreen(
                            specs = state.multiViewSpecs,
                            onClose = viewModel::closeMultiView,
                            subtitleSize = state.settings.subtitleSize,
                            subtitleStyle = state.settings.subtitleStyle,
                        )
                        SnackbarHost(
                            snackbar,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp),
                        )
                    }
                    return@CompositionLocalProvider
                }
                else -> Unit
            }
            BackHandler(enabled = state.canGoBack) { viewModel.back() }

            val topBarModalContribution = remember(routeModalState) {
                RouteModalContribution(routeModalState)
            }
            DisposableEffect(topBarModalContribution) {
                onDispose(topBarModalContribution::close)
            }
            val showTelevisionNavigation =
                deviceClass.isTelevision && shouldShowCompactNavigation(state.route)
            val overlayTelevisionNavigation =
                showTelevisionNavigation && state.route.browseJourneyKey() != null
            val shellModalActive =
                state.parentalPromptVisible || state.playerModalVisible || routeModalState.isActive
            // Back at a root tab steps out instead of leaving at once: content -> current tab ->
            // "Press Back again to exit". A stray press therefore never closes the app.
            var televisionNavigationHasFocus by remember { mutableStateOf(false) }
            var exitConfirmationArmedAt by remember { mutableStateOf<Long?>(null) }
            val activity = LocalActivity.current
            LaunchedEffect(state.route) { exitConfirmationArmedAt = null }
            LaunchedEffect(exitConfirmationArmedAt) {
                if (exitConfirmationArmedAt != null) {
                    delay(TV_EXIT_CONFIRMATION_WINDOW_MS)
                    exitConfirmationArmedAt = null
                }
            }
            val televisionRootBackEnabled = showTelevisionNavigation && !state.canGoBack && !shellModalActive
            val handleTelevisionRootBack: () -> Unit = {
                val now = android.os.SystemClock.elapsedRealtime()
                val action = tvRootBackAction(televisionNavigationHasFocus, exitConfirmationArmedAt, now)
                navTrace { "rootBack navigationHasFocus=$televisionNavigationHasFocus armedAt=$exitConfirmationArmedAt action=$action" }
                when (action) {
                    TvRootBackAction.FOCUS_NAVIGATION -> {
                        televisionNavigationRevealSignal++
                        runCatching { navFocusRequester.requestFocus() }
                    }
                    TvRootBackAction.ARM_EXIT -> {
                        exitConfirmationArmedAt = now
                        // The platform clears focus after an unconsumed Back; keep the tab focused
                        // so the next Back is read as the confirmation.
                        runCatching { navFocusRequester.requestFocus() }
                    }
                    TvRootBackAction.IGNORE -> Unit
                    TvRootBackAction.EXIT -> activity?.finish()
                }
            }
            // Used only when nothing in the window has focus. With a focused node, Compose treats an
            // unconsumed Back as a focus-group exit and swallows it whenever focus moves, so the
            // shell consumes Back in its own key handler below (after every screen had its turn).
            BackHandler(enabled = televisionRootBackEnabled, onBack = handleTelevisionRootBack)
            val requestTelevisionContentFocus: (AppRoute) -> Unit = { route ->
                televisionNavigationDimSignal++
                // A quick Down can arrive before the newly focused tab's route has composed.
                // Deliver the signal only to that route, after its content targets attach.
                if (viewModel.state.value.route != route) navigateRoot(route)
                pendingNavigationContentFocusRoute = route
            }
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                bottomBar = {
                    if (!deviceClass.usesSideNavigation && shouldShowCompactNavigation(state.route)) {
                        NavigationBar {
                            compactMainNav.forEach { item ->
                                NavigationBarItem(
                                    selected = rootMatches(state.route, item.route),
                                    onClick = { viewModel.navigateRoot(item.route) },
                                    icon = { Icon(item.icon, item.label) },
                                    label = {
                                        Text(
                                            item.label,
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                    }
                },
            ) { padding ->
                // Scaffold already paints the background color; repeating it here added a second
                // full-screen fill to every TV frame.
                Row(
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(
                            horizontal = deviceClass.appShellHorizontalPadding,
                            vertical = deviceClass.appShellVerticalPadding,
                        )
                        .onPreviewKeyEvent { event ->
                            if (handleSportsAlertKey(event, state.sportsAlert, viewModel::acceptSportsAlert, viewModel::dismissSportsAlert)) {
                                return@onPreviewKeyEvent true
                            }
                            if (exitConfirmationArmedAt != null && event.type == KeyEventType.KeyDown &&
                                event.key != Key.Back && event.key != Key.Escape
                            ) {
                                exitConfirmationArmedAt = null
                            }
                            if (
                                shouldRevealTelevisionNavigation(
                                    key = event.key,
                                    action = event.nativeKeyEvent.action,
                                    repeatCount = event.nativeKeyEvent.repeatCount,
                                    overlayNavigation = overlayTelevisionNavigation,
                                    modalActive = shellModalActive,
                                )
                            ) {
                                televisionNavigationRevealSignal++
                            }
                            handleTvShortcut(
                                event = event,
                                deviceClass = deviceClass,
                                route = state.route,
                                modalActive = shellModalActive,
                                onFocusNavigation = {
                                    televisionNavigationRevealSignal++
                                    runCatching { navFocusRequester.requestFocus() }
                                },
                                onNavigateRoot = { route ->
                                    navigateRoot(route)
                                    pendingNavigationContentFocusRoute = route
                                },
                            )
                        }
                        .onKeyEvent { event ->
                            if (!televisionRootBackEnabled || (event.key != Key.Back && event.key != Key.Escape)) {
                                return@onKeyEvent false
                            }
                            // One action per press; consuming the down event keeps focus in place.
                            if (event.type == KeyEventType.KeyUp) handleTelevisionRootBack()
                            true
                        },
                ) {
                    if (deviceClass == AppDeviceClass.Wide) {
                        SideNavigation(
                            state = state,
                            viewModel = viewModel,
                            deviceClass = deviceClass,
                            navFocusRequester = navFocusRequester,
                            onRequestContentFocus = requestRouteContentFocus,
                        )
                    }
                    val routeAlpha = remember { Animatable(1f) }
                    LaunchedEffect(state.route) {
                        // Ease each destination in without retaining the previous route's
                        // composition or focus targets. Rapid tab traversal never dims below
                        // the starting opacity, so content stays legible while a key is held.
                        if (routeAlpha.value > ROUTE_FADE_START_ALPHA) routeAlpha.snapTo(ROUTE_FADE_START_ALPHA)
                        routeAlpha.animateTo(1f, tween(ROUTE_FADE_MILLIS, easing = LinearOutSlowInEasing))
                    }
                    val routeBody: @Composable () -> Unit = {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer { alpha = routeAlpha.value }
                                .focusGroup()
                                .padding(horizontal = deviceClass.contentHorizontalPadding),
                        ) {
                            val journeyKey = state.route.savedJourneyKey()
                            CompositionLocalProvider(LocalTvBrowsePreparationCache provides browsePreparationCache) {
                                if (journeyKey == null) {
                                    RouteContent(state, viewModel, requestNotificationPermissionForRecording)
                                } else {
                                    journeyStateHolder.SaveableStateProvider(journeyKey) {
                                        CompositionLocalProvider(
                                            LocalBrowseJourneyRouteKey provides journeyKey,
                                            LocalBrowseJourneyFocusRestoreSettled provides
                                                (!state.route.supportsPersonalizedFeed() || !state.continuationFeed.loading),
                                        ) {
                                            RouteContent(state, viewModel, requestNotificationPermissionForRecording)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // Keep the bar attached when Sports changes overlay content to a normal
                    // header. Recreating it resets remote focus to the first tab mid-press.
                    if (showTelevisionNavigation) {
                        Box(Modifier.fillMaxSize()) {
                            TelevisionTopNavigation(
                                state = state,
                                onNavigateRoot = navigateRoot,
                                onSelectProvider = viewModel::selectProvider,
                                onOpenProviderEditor = { viewModel.openProviderEditor() },
                                navFocusRequester = navFocusRequester,
                                onRequestContentFocus = requestTelevisionContentFocus,
                                onModalActiveChange = topBarModalContribution::update,
                                autoDim = overlayTelevisionNavigation,
                                revealSignal = televisionNavigationRevealSignal,
                                dimSignal = televisionNavigationDimSignal,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .zIndex(2f)
                                    .onFocusChanged { televisionNavigationHasFocus = it.hasFocus },
                            )
                            CompositionLocalProvider(
                                LocalTvShellContentTopInset provides
                                    if (overlayTelevisionNavigation) TvBrowseNavigationOverlayHeight else 0.dp,
                            ) {
                                Box(
                                    Modifier.fillMaxSize().padding(
                                        top = if (overlayTelevisionNavigation) 0.dp else TvBrowseNavigationOverlayHeight,
                                    ),
                                ) {
                                    routeBody()
                                }
                            }
                            TelevisionExitConfirmation(
                                visible = exitConfirmationArmedAt != null,
                                modifier = Modifier.align(Alignment.BottomCenter).zIndex(3f),
                            )
                        }
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            if (state.route !is AppRoute.SearchEditions &&
                                (state.route !is AppRoute.Details || !deviceClass.isTelevision)
                            ) {
                                TopBar(
                                    state,
                                    viewModel,
                                    deviceClass,
                                    onModalActiveChange = topBarModalContribution::update,
                                )
                            }
                            routeBody()
                        }
                    }
                }
            }
            ParentalPinDialog(state,
                { pin -> viewModel.submitParentalPin(pin, state.parentalPromptRequestId, state.accountBoundaryEpoch) },
                { viewModel.dismissParentalPrompt(state.parentalPromptRequestId, state.accountBoundaryEpoch) })
        }
    }
}

@Composable
internal fun StartupFailurePane(
    message: String,
    requestInitialFocus: Boolean,
    onRetry: () -> Unit,
) {
    val retryFocusRequester = remember { FocusRequester() }
    LaunchedEffect(requestInitialFocus) {
        if (requestInitialFocus) {
            withFrameNanos { }
            runCatching { retryFocusRequester.requestFocus() }
        }
    }
    Box(
        modifier = Modifier.fillMaxSize().padding(36.dp).testTag(StartupTestTags.Error),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Couldn't open your library", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilledTonalButton(
                onClick = onRetry,
                modifier = Modifier.focusRequester(retryFocusRequester).testTag(StartupTestTags.Retry),
            ) {
                Text("Retry")
            }
        }
    }
}

internal fun AppUiState.meaningfulProviderOptions(): List<ProviderProfile> = providers
    .asSequence()
    .filter(ProviderProfile::enabled)
    .groupBy { provider -> catalogProviderAliases[provider.id] ?: provider.id }
    .map { (canonicalId, aliases) ->
        aliases.firstOrNull { provider -> provider.id == canonicalId } ?: aliases.first()
    }

internal const val TV_EXIT_CONFIRMATION_WINDOW_MS = 3_000L

/** One physical Back can reach the dispatcher twice on Fire OS; a real second press is slower. */
internal const val TV_EXIT_CONFIRMATION_MIN_INTERVAL_MS = 400L

internal enum class TvRootBackAction { FOCUS_NAVIGATION, ARM_EXIT, IGNORE, EXIT }

/** Back at a root tab: leave the content for the tab bar, then ask for a second Back to exit. */
internal fun tvRootBackAction(navigationHasFocus: Boolean, exitArmedAt: Long?, now: Long): TvRootBackAction {
    val sinceArmed = exitArmedAt?.let { now - it }
    return when {
        sinceArmed != null && sinceArmed in 0 until TV_EXIT_CONFIRMATION_MIN_INTERVAL_MS -> TvRootBackAction.IGNORE
        sinceArmed != null && sinceArmed in 0..TV_EXIT_CONFIRMATION_WINDOW_MS -> TvRootBackAction.EXIT
        !navigationHasFocus -> TvRootBackAction.FOCUS_NAVIGATION
        else -> TvRootBackAction.ARM_EXIT
    }
}

internal object TelevisionExitConfirmationTestTags {
    const val Hint = "tv-exit-confirmation"
}

@Composable
private fun TelevisionExitConfirmation(visible: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(120)) + slideInVertically(tween(160)) { it / 2 },
        exit = fadeOut(tween(160)),
        modifier = modifier.padding(bottom = 40.dp),
    ) {
        // The bar drains over the confirmation window, so the time left is visible.
        val remaining = remember { Animatable(1f) }
        LaunchedEffect(Unit) {
            remaining.animateTo(0f, tween(TV_EXIT_CONFIRMATION_WINDOW_MS.toInt(), easing = LinearEasing))
        }
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = .94f),
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shadowElevation = 8.dp,
            modifier = Modifier
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag(TelevisionExitConfirmationTestTags.Hint),
        ) {
            Column(Modifier.width(IntrinsicSize.Max)) {
                Row(
                    modifier = Modifier.padding(start = 20.dp, end = 24.dp, top = 14.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(22.dp))
                    Text("Press Back again to exit", style = MaterialTheme.typography.titleMedium)
                }
                Box(
                    Modifier
                        .fillMaxWidth(remaining.value)
                        .height(3.dp)
                        .background(MaterialTheme.colorScheme.inversePrimary),
                )
            }
        }
    }
}

@Composable
internal fun TelevisionTopNavigation(
    state: AppUiState,
    onNavigateRoot: (AppRoute) -> Unit,
    onSelectProvider: (Long?) -> Unit,
    onOpenProviderEditor: () -> Unit,
    navFocusRequester: FocusRequester,
    onRequestContentFocus: (AppRoute) -> Unit,
    onModalActiveChange: (Boolean) -> Unit,
    autoDim: Boolean,
    revealSignal: Int,
    dimSignal: Int,
    modifier: Modifier = Modifier,
) {
    val journeyState = LocalBrowseJourneyState.current
    val navigateRoot: (AppRoute) -> Unit = { route ->
        // The navigation owns this boundary even when hosted outside the application shell.
        journeyState?.cancelFocusRestoresForRootNavigation(state.route, route)
        onNavigateRoot(route)
    }
    var providerMenu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    val viewerSession = rememberViewerSession()
    val viewerState = collectViewerState(viewerSession)
    var viewerDialog by remember { mutableStateOf(false) }
    var navigationContainsFocus by remember { mutableStateOf(false) }
    var pendingFocusedRoute by remember { mutableStateOf<AppRoute?>(null) }
    // A tab opens once focus rests on it; crossing tabs with the remote opens none on the way.
    val latestRoute by rememberUpdatedState(state.route)
    val latestNavigateRoot by rememberUpdatedState(navigateRoot)
    val tabRestScope = rememberCoroutineScope()
    val tabRest = remember(tabRestScope) {
        TvTabFocusRest(tabRestScope) { route ->
            if (!rootMatches(latestRoute, route)) {
                pendingFocusedRoute = route
                latestNavigateRoot(route)
            }
        }
    }
    // OK on a tab, or Down into its page, opens it without waiting for focus to rest.
    val openTabNow: (AppRoute, Boolean) -> Unit = { route, alreadyOpen ->
        tabRest.cancel()
        if (!alreadyOpen) pendingFocusedRoute = route
        navigateRoot(route)
    }
    val enterTabContent: (AppRoute, Boolean) -> Unit = { route, alreadyOpen ->
        tabRest.cancel()
        // The shell opens a tab that is still waiting for focus to rest before moving into it.
        if (!alreadyOpen) pendingFocusedRoute = route
        onRequestContentFocus(route)
    }
    var transientlyRevealed by remember { mutableStateOf(false) }
    var observedRevealSignal by remember { mutableIntStateOf(revealSignal) }
    var observedDimSignal by remember { mutableIntStateOf(dimSignal) }
    val setProviderMenuVisible: (Boolean) -> Unit = { visible ->
        providerMenu = visible
        onModalActiveChange(visible || moreMenu || viewerDialog)
    }
    val setMoreMenuVisible: (Boolean) -> Unit = { visible ->
        moreMenu = visible
        onModalActiveChange(providerMenu || visible || viewerDialog)
    }
    val setViewerDialogVisible: (Boolean) -> Unit = { visible ->
        viewerDialog = visible
        onModalActiveChange(providerMenu || moreMenu || visible)
    }
    DisposableEffect(Unit) {
        onDispose { onModalActiveChange(false) }
    }
    LaunchedEffect(autoDim, revealSignal) {
        if (revealSignal == observedRevealSignal) return@LaunchedEffect
        observedRevealSignal = revealSignal
        if (autoDim) {
            transientlyRevealed = true
            delay(TELEVISION_NAVIGATION_REVEAL_MILLIS)
            transientlyRevealed = false
        }
    }
    LaunchedEffect(autoDim, dimSignal) {
        if (dimSignal == observedDimSignal) return@LaunchedEffect
        observedDimSignal = dimSignal
        if (autoDim) transientlyRevealed = false
    }

    val selectedPrimaryIndex = primaryNav.indexOfFirst { item -> rootMatches(state.route, item.route) }
    val searchSelected = state.route == AppRoute.Search
    val utilitySelected = selectedPrimaryIndex < 0 && !searchSelected
    LaunchedEffect(state.route) {
        val focusedRoute = pendingFocusedRoute
        if (focusedRoute != null) {
            // Horizontal navigation already moved focus. A delayed route composition must
            // never send it back to an earlier tab while more remote presses are arriving.
            if (focusedRoute == state.route) pendingFocusedRoute = null
            return@LaunchedEffect
        }
        // Keep remote shortcuts and other route changes aligned with the highlighted tab
        // when focus is already in navigation. Content focus remains owned by the page.
        if (navigationContainsFocus && !providerMenu && !moreMenu) {
            runCatching { navFocusRequester.requestFocus() }
        }
    }
    val providerOptions = remember(state.providers, state.catalogProviderAliases) {
        state.meaningfulProviderOptions()
    }
    val selectedCanonicalProviderId = state.selectedProviderId?.let { providerId ->
        state.catalogProviderAliases[providerId] ?: providerId
    }
    val selectedProviderOption = providerOptions.firstOrNull { provider ->
        (state.catalogProviderAliases[provider.id] ?: provider.id) == selectedCanonicalProviderId
    }
    val providerName = selectedProviderOption?.name ?: "All providers"
    val navigationAlpha by animateFloatAsState(
        targetValue = televisionNavigationTargetAlpha(
            autoDim = autoDim,
            containsFocus = navigationContainsFocus,
            transientlyRevealed = transientlyRevealed,
            menuVisible = providerMenu || moreMenu,
        ),
        animationSpec = tween(durationMillis = 140),
        label = "tv-navigation-prominence",
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(TvBrowseNavigationOverlayHeight)
            // Modulate each draw instead of compositing the whole bar offscreen. A dimmed
            // 1920 × 104 layer otherwise costs an extra GPU pass on every browse frame.
            .graphicsLayer {
                alpha = navigationAlpha
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.background.copy(alpha = .82f),
                        MaterialTheme.colorScheme.background.copy(alpha = .48f),
                    ),
                ),
            )
            .onFocusChanged { navigationContainsFocus = it.hasFocus }
            .focusProperties {
                onEnter = {
                    // Touch input or a removed content target can leave the window without
                    // keyboard focus. Directional re-entry must land on the current tab;
                    // falling through to Home would open it once focus rests. Explicit
                    // requests for a particular child keep their target.
                    if (requestedFocusDirection != FocusDirection.Enter) {
                        navFocusRequester.requestFocus()
                    }
                }
            }
            .focusGroup()
            // The tabs start and end on the same screen margin as the shelves below them.
            .padding(horizontal = TvScreenGutter, vertical = 2.dp)
            .testTag(TelevisionNavigationTestTags.Bar),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        primaryNav.forEachIndexed { index, item ->
            TelevisionNavigationItem(
                item = item,
                selected = index == selectedPrimaryIndex,
                focusRequester = if (index == selectedPrimaryIndex) {
                    navFocusRequester
                } else {
                    null
                },
                onRequestContentFocus = { enterTabContent(item.route, index == selectedPrimaryIndex) },
                onFocused = { tabRest.onFocused(item.route, alreadyOpen = index == selectedPrimaryIndex) },
                onFocusLost = { tabRest.onFocusLost(item.route) },
                onClick = { openTabNow(item.route, index == selectedPrimaryIndex) },
            )
        }
        Spacer(Modifier.weight(1f))
        TelevisionNavigationAction(
            icon = Icons.Rounded.Search,
            label = "Search",
            selected = searchSelected,
            modifier = Modifier
                .then(if (searchSelected) Modifier.focusRequester(navFocusRequester) else Modifier)
                .testTag(TopBarTestTags.SearchAction),
            onRequestContentFocus = { enterTabContent(AppRoute.Search, searchSelected) },
            onFocused = { tabRest.onFocused(AppRoute.Search, alreadyOpen = searchSelected) },
            onFocusLost = { tabRest.onFocusLost(AppRoute.Search) },
            onClick = { openTabNow(AppRoute.Search, searchSelected) },
        )
        Box {
            TelevisionNavigationAction(
                icon = Icons.Rounded.MoreVert,
                label = "More",
                selected = utilitySelected,
                modifier = Modifier
                    .then(if (utilitySelected) Modifier.focusRequester(navFocusRequester) else Modifier)
                    .testTag(TopBarTestTags.MoreAction),
                onRequestContentFocus = { onRequestContentFocus(state.route) },
                onClick = { setMoreMenuVisible(true) },
            )
            DropdownMenu(
                expanded = moreMenu,
                onDismissRequest = { setMoreMenuVisible(false) },
                modifier = Modifier
                    .widthIn(max = topBarProviderMenuMaxWidth(AppDeviceClass.Television))
                    .testTag(TopBarTestTags.MoreMenu)
                    .consumeTvModalEscapingKeys(onBack = { setMoreMenuVisible(false) }),
            ) {
                // The provider filter is a rare choice, so it lives here rather than in the tab
                // bar, and only when there is more than one provider to choose from.
                if (providerOptions.size > 1) {
                    AppMenuItem(
                        text = { Text("Provider: $providerName", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = {
                            // Open the choice before closing More so the shell never sees no menu.
                            setProviderMenuVisible(true)
                            setMoreMenuVisible(false)
                        },
                        trailingIcon = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) },
                        modifier = Modifier
                            .semantics { stateDescription = providerName }
                            .testTag(TopBarTestTags.ProviderSelector),
                    )
                    HorizontalDivider()
                }
                AppMenuItem(text = { Text("Guide") }, onClick = { setMoreMenuVisible(false); navigateRoot(AppRoute.Guide) })
                // TV names favourites "My list", as Details' toggle and the Series tab row do.
                AppMenuItem(text = { Text(MY_LIST_LABEL) }, onClick = { setMoreMenuVisible(false); navigateRoot(AppRoute.Favorites) })
                AppMenuItem(text = { Text("Recordings") }, onClick = { setMoreMenuVisible(false); navigateRoot(AppRoute.Recordings) })
                AppMenuItem(text = { Text("Providers") }, onClick = { setMoreMenuVisible(false); navigateRoot(AppRoute.Providers) })
                AppMenuItem(text = { Text("Settings") }, onClick = { setMoreMenuVisible(false); navigateRoot(AppRoute.Settings) })
                AppMenuItem(text = { Text("Add provider") }, onClick = { setMoreMenuVisible(false); onOpenProviderEditor() })
            }
            DropdownMenu(
                expanded = providerMenu,
                onDismissRequest = { setProviderMenuVisible(false) },
                modifier = Modifier
                    .widthIn(max = topBarProviderMenuMaxWidth(AppDeviceClass.Television))
                    .testTag(TopBarTestTags.ProviderMenu)
                    .consumeTvModalEscapingKeys(onBack = { setProviderMenuVisible(false) }),
            ) {
                val check: @Composable () -> Unit = { Icon(Icons.Rounded.Check, contentDescription = "Selected") }
                AppMenuItem(
                    text = { Text("All providers", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = { setProviderMenuVisible(false); onSelectProvider(null) },
                    trailingIcon = check.takeIf { selectedProviderOption == null },
                    modifier = Modifier.semantics { selected = selectedProviderOption == null },
                )
                providerOptions.forEach { provider ->
                    AppMenuItem(
                        text = { Text(provider.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = { setProviderMenuVisible(false); onSelectProvider(provider.id) },
                        trailingIcon = check.takeIf { provider == selectedProviderOption },
                        modifier = Modifier.semantics { selected = provider == selectedProviderOption },
                    )
                }
            }
        }
        // The viewer's avatar sits last, like a launcher's profile: one press opens the picker.
        if (viewerState.available && viewerSession != null) {
            TelevisionViewerAction(
                profile = viewerState.active,
                onRequestContentFocus = { onRequestContentFocus(state.route) },
                onClick = { setViewerDialogVisible(true) },
            )
            if (viewerDialog) {
                ViewerProfilesDialog(
                    viewerSession,
                    onDismiss = { setViewerDialogVisible(false) },
                    onSwitched = { navigateRoot(AppRoute.Home) },
                    boundaryEpoch = state.accountBoundaryEpoch,
                    homeReady = rememberViewerHomeReady(state, television = true),
                )
            }
        }
    }
}

@Composable
private fun TelevisionViewerAction(
    profile: ViewerProfile,
    onRequestContentFocus: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(48.dp)
            .onFocusChanged { focused = it.isFocused }
            .televisionNavigationDownHandler(onRequestContentFocus)
            .semantics { contentDescription = "Switch viewer. Watching as ${profile.displayLabel()}" }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .testTag(ViewerProfileTestTags.TopBarAction),
        contentAlignment = Alignment.Center,
    ) {
        ViewerAvatar(
            profile,
            size = 34.dp,
            modifier = Modifier
                .border(
                    width = 2.5.dp,
                    color = if (focused) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                    shape = RoundedCornerShape(8.dp),
                )
                .padding(if (focused) 3.dp else 0.dp),
        )
    }
}

@Composable
private fun TelevisionNavigationItem(
    item: NavItem,
    selected: Boolean,
    focusRequester: FocusRequester?,
    onRequestContentFocus: () -> Unit,
    onFocused: () -> Unit,
    onFocusLost: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val colors = televisionNavigationColors(focused, selected)
    Box(
        modifier = Modifier
            .height(48.dp)
            .televisionNavigationPill(colors.container)
            .zIndex(if (focused) 1f else 0f)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused() else onFocusLost()
                if (BuildConfig.DEBUG && it.isFocused) {
                    android.util.Log.d("NavTrace", "tabFocus label=${item.label}")
                }
            }
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .testTag(TelevisionNavigationTestTags.item(item.label))
            .semantics { this.selected = selected }
            .televisionNavigationDownHandler(onRequestContentFocus)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                item.label,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp),
                color = colors.content.value,
                maxLines = 1,
                style = MaterialTheme.typography.labelLarge,
                // The row measures each tab from its label. Changing weight on selection
                // changes that width and visibly shifts the following tabs on route changes.
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(2.dp))
            TelevisionNavigationUnderline(item.label, selected, focused)
        }
    }
}

@Composable
private fun TelevisionNavigationAction(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onRequestContentFocus: () -> Unit,
    onFocused: () -> Unit = {},
    onFocusLost: () -> Unit = {},
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val colors = televisionNavigationColors(focused, selected)
    Box(
        modifier = modifier
            .size(48.dp)
            .televisionNavigationPill(colors.container)
            .zIndex(if (focused) 1f else 0f)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused() else onFocusLost()
            }
            .semantics { this.selected = selected }
            .televisionNavigationDownHandler(onRequestContentFocus)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(21.dp), tint = colors.content.value)
            Spacer(Modifier.height(4.dp))
            TelevisionNavigationUnderline(label, selected, focused)
        }
    }
}

@Composable
private fun TelevisionNavigationUnderline(
    label: String,
    selected: Boolean,
    focused: Boolean,
) {
    // The focused tab is already a solid pill; the underline marks the current destination.
    val visibleFraction = animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "tv-navigation-underline",
    )
    val color = if (focused) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.primary
    Box(
        Modifier
            .width(24.dp)
            .height(3.dp)
            .drawBehind {
                val fraction = visibleFraction.value
                if (fraction <= 0f) return@drawBehind
                val width = size.width * fraction
                drawRoundRect(
                    color = color,
                    topLeft = Offset((size.width - width) / 2f, 0f),
                    size = Size(width, size.height),
                    cornerRadius = CornerRadius(size.height / 2f),
                )
            }
            .testTag(TelevisionNavigationTestTags.focusIndicator(label)),
    )
}

private class TelevisionNavigationColors(
    val container: State<Color>,
    val content: State<Color>,
)

/** Focus reads as an opaque high-contrast pill, matching current TV launcher conventions. */
@Composable
private fun televisionNavigationColors(focused: Boolean, selected: Boolean): TelevisionNavigationColors {
    val scheme = MaterialTheme.colorScheme
    val spec = tween<Color>(durationMillis = 140, easing = FastOutSlowInEasing)
    val container = animateColorAsState(
        targetValue = if (focused) scheme.onSurface else scheme.onSurface.copy(alpha = 0f),
        animationSpec = spec,
        label = "tv-navigation-container",
    )
    val content = animateColorAsState(
        targetValue = when {
            focused -> scheme.surface
            selected -> scheme.onSurface
            else -> scheme.onSurfaceVariant
        },
        animationSpec = spec,
        label = "tv-navigation-content",
    )
    return remember(container, content) { TelevisionNavigationColors(container, content) }
}

private fun Modifier.televisionNavigationPill(color: State<Color>): Modifier = drawBehind {
    val fill = color.value
    if (fill.alpha <= 0f) return@drawBehind
    drawRoundRect(color = fill, cornerRadius = CornerRadius(size.height / 2f))
}

private const val ROUTE_FADE_MILLIS = 180
private const val ROUTE_FADE_START_ALPHA = .35f

private fun Modifier.televisionNavigationDownHandler(onRequestContentFocus: () -> Unit): Modifier =
    onPreviewKeyEvent { event ->
        if (event.key != Key.DirectionDown) return@onPreviewKeyEvent false
        when (oneShotTvKeyDisposition(event.nativeKeyEvent.action, event.nativeKeyEvent.repeatCount)) {
            OneShotTvKeyDisposition.Invoke -> {
                onRequestContentFocus()
                true
            }
            OneShotTvKeyDisposition.Consume -> true
            OneShotTvKeyDisposition.Ignore -> false
        }
    }

@Composable
private fun SideNavigation(
    state: AppUiState,
    viewModel: AppViewModel,
    deviceClass: AppDeviceClass,
    navFocusRequester: FocusRequester,
    onRequestContentFocus: () -> Unit,
) {
    val providerSelected = rootMatches(state.route, AppRoute.Providers)
    val settingsSelected = rootMatches(state.route, AppRoute.Settings)
    val selectedMainIndex = mainNav.indexOfFirst { rootMatches(state.route, it.route) }
    val fallbackFocusIndex = if (selectedMainIndex < 0 && !providerSelected && !settingsSelected) 0 else -1
    val scrollState = rememberScrollState()
    Column(
        Modifier
            .width(deviceClass.sideNavigationWidth)
            .fillMaxHeight()
            .focusGroup()
            .then(if (deviceClass.isTelevision) Modifier.verticalScroll(scrollState) else Modifier)
            .padding(horizontal = if (deviceClass.isTelevision) 16.dp else 14.dp, vertical = if (deviceClass.isTelevision) 4.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(if (deviceClass.isTelevision) 2.dp else 4.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = if (deviceClass.isTelevision) 34.dp else 52.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.primary) {
                Icon(
                    Icons.Rounded.LiveTv,
                    null,
                    Modifier.padding(if (deviceClass.isTelevision) 6.dp else 9.dp).size(if (deviceClass.isTelevision) 20.dp else 24.dp),
                    tint = MaterialTheme.colorScheme.onPrimary,
                )
            }
            Text("Open IPTV", Modifier.padding(start = 10.dp), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        }
        if (!deviceClass.isTelevision) Spacer(Modifier.height(5.dp))
        mainNav.forEachIndexed { index, item ->
            val selected = rootMatches(state.route, item.route)
            SideNavigationItem(item, selected, deviceClass, if (selected || index == fallbackFocusIndex) navFocusRequester else null, onRequestContentFocus) {
                viewModel.navigateRoot(item.route)
            }
        }
        if (deviceClass.isTelevision) Spacer(Modifier.height(2.dp)) else Spacer(Modifier.weight(1f))
        SideNavigationItem(NavItem("Providers", Icons.Rounded.Source, AppRoute.Providers), providerSelected, deviceClass, if (providerSelected) navFocusRequester else null, onRequestContentFocus) {
            viewModel.navigateRoot(AppRoute.Providers)
        }
        SideNavigationItem(NavItem("Settings", Icons.Rounded.Settings, AppRoute.Settings), settingsSelected, deviceClass, if (settingsSelected) navFocusRequester else null, onRequestContentFocus) {
            viewModel.navigateRoot(AppRoute.Settings)
        }
    }
}

@Composable
private fun SideNavigationItem(
    item: NavItem,
    selected: Boolean,
    deviceClass: AppDeviceClass,
    focusRequester: FocusRequester?,
    onRequestContentFocus: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused) focusScaleFor(deviceClass) else 1f,
        animationSpec = FocusScaleAnimationSpec,
        label = "nav-focus-scale",
    )
    val container = when {
        selected -> MaterialTheme.colorScheme.primaryContainer
        focused -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.surface
    }
    val contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (deviceClass.isTelevision) 36.dp else 46.dp)
            .onPreviewKeyEvent { event ->
                if (event.key != Key.DirectionRight) return@onPreviewKeyEvent false
                when (oneShotTvKeyDisposition(event.nativeKeyEvent.action, event.nativeKeyEvent.repeatCount)) {
                    OneShotTvKeyDisposition.Invoke -> {
                        onRequestContentFocus()
                        true
                    }
                    OneShotTvKeyDisposition.Consume -> true
                    OneShotTvKeyDisposition.Ignore -> false
                }
            }
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .testTag(SideNavigationTestTags.item(item.label))
            .scale(scale)
            .zIndex(if (focused) 1f else 0f)
            .onFocusChanged { focused = it.isFocused },
        shape = RoundedCornerShape(8.dp),
        color = container,
        contentColor = contentColor,
        border = if (focused) {
            BorderStroke(if (deviceClass.isTelevision) TelevisionFocusBorderWidth else 2.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        },
        shadowElevation = if (focused) 8.dp else 0.dp,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = if (deviceClass.isTelevision) 4.dp else 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(item.icon, null, Modifier.size(if (deviceClass.isTelevision) 22.dp else 24.dp))
            Text(item.label, Modifier.padding(start = 12.dp).weight(1f), fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
        }
    }
}

@Composable
private fun TopBar(
    state: AppUiState,
    viewModel: AppViewModel,
    deviceClass: AppDeviceClass,
    onModalActiveChange: (Boolean) -> Unit = {},
) {
    TopBarContent(
        state = state,
        deviceClass = deviceClass,
        onBack = viewModel::back,
        onSelectProvider = viewModel::selectProvider,
        onNavigateRoot = viewModel::navigateRoot,
        onAddProvider = { viewModel.openProviderEditor() },
        onMenuModalActiveChange = onModalActiveChange,
    )
}

@Composable
internal fun TopBarContent(
    state: AppUiState,
    deviceClass: AppDeviceClass,
    onBack: () -> Unit,
    onSelectProvider: (Long?) -> Unit,
    onNavigateRoot: (AppRoute) -> Unit,
    onAddProvider: () -> Unit,
    onMenuModalActiveChange: (Boolean) -> Unit = {},
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(
                horizontal = deviceClass.topBarHorizontalPadding,
                vertical = if (deviceClass.isTelevision) 4.dp else 10.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val contextTitle = contextualTopBarTitle(state)
        if (contextTitle != null) {
            if (shouldShowSoftBackAffordance(state.canGoBack, deviceClass)) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                }
            }
            Text(
                contextTitle,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() }
                    .testTag(TopBarTestTags.ContextTitle),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            return@Row
        }
        var providerMenu by remember { mutableStateOf(false) }
        var moreMenu by remember { mutableStateOf(false) }
        val setProviderMenuVisible: (Boolean) -> Unit = { visible ->
            providerMenu = visible
            onMenuModalActiveChange(visible || moreMenu)
        }
        val setMoreMenuVisible: (Boolean) -> Unit = { visible ->
            moreMenu = visible
            onMenuModalActiveChange(providerMenu || visible)
        }
        DisposableEffect(Unit) {
            onDispose { onMenuModalActiveChange(false) }
        }
        val providerName = state.providers.firstOrNull { it.id == state.selectedProviderId }?.name ?: "All providers"
        if (shouldShowSoftBackAffordance(state.canGoBack, deviceClass)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        }
        Box(Modifier.weight(1f)) {
            TextButton(
                onClick = { setProviderMenuVisible(true) },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = "Provider filter"
                        stateDescription = providerName
                    }
                    .testTag(TopBarTestTags.ProviderSelector),
            ) {
                Text(
                    providerName,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DropdownMenu(
                expanded = providerMenu,
                onDismissRequest = { setProviderMenuVisible(false) },
                modifier = Modifier
                    .widthIn(max = topBarProviderMenuMaxWidth(deviceClass))
                    .testTag(TopBarTestTags.ProviderMenu)
                    .consumeTvModalEscapingKeys(onBack = { setProviderMenuVisible(false) }),
            ) {
                AppMenuItem(
                    text = { Text("All providers", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = { setProviderMenuVisible(false); onSelectProvider(null) },
                )
                state.providers.filter { it.enabled }.forEach { provider ->
                    AppMenuItem(
                        text = { Text(provider.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = { setProviderMenuVisible(false); onSelectProvider(provider.id) },
                    )
                }
            }
        }
        if (!deviceClass.usesSideNavigation) {
            IconButton(onClick = { onNavigateRoot(AppRoute.Search) }, modifier = Modifier.testTag(TopBarTestTags.SearchAction)) {
                Icon(Icons.Rounded.Search, "Search")
            }
        }
        if (!deviceClass.isTelevision) {
            val viewerSession = rememberViewerSession()
            val viewerState = collectViewerState(viewerSession)
            var viewerDialog by remember { mutableStateOf(false) }
            if (viewerState.available && viewerSession != null) {
                IconButton(
                    onClick = {
                        viewerDialog = true
                        onMenuModalActiveChange(true)
                    },
                    modifier = Modifier.testTag(ViewerProfileTestTags.TopBarAction),
                ) {
                    ViewerAvatar(
                        viewerState.active,
                        size = 28.dp,
                        modifier = Modifier.semantics {
                            contentDescription = "Switch viewer. Watching as ${viewerState.active.displayLabel()}"
                        },
                    )
                }
                if (viewerDialog) {
                    ViewerProfilesDialog(
                        viewerSession,
                        onDismiss = {
                            viewerDialog = false
                            onMenuModalActiveChange(false)
                        },
                        onSwitched = { onNavigateRoot(AppRoute.Home) },
                        boundaryEpoch = state.accountBoundaryEpoch,
                        homeReady = rememberViewerHomeReady(state, deviceClass.isTelevision),
                    )
                }
            }
        }
        IconButton(onClick = onAddProvider, modifier = Modifier.testTag(TopBarTestTags.AddProviderAction)) {
            Icon(Icons.Rounded.Add, "Add provider")
        }
        if (!deviceClass.usesSideNavigation) {
            Box {
                IconButton(onClick = { setMoreMenuVisible(true) }, modifier = Modifier.testTag(TopBarTestTags.MoreAction)) {
                    Icon(Icons.Rounded.MoreVert, "More")
                }
                DropdownMenu(
                    expanded = moreMenu,
                    onDismissRequest = { setMoreMenuVisible(false) },
                    modifier = Modifier
                        .testTag(TopBarTestTags.MoreMenu)
                        .consumeTvModalEscapingKeys(onBack = { setMoreMenuVisible(false) }),
                ) {
                    AppMenuItem(text = { Text("Favorites") }, onClick = { setMoreMenuVisible(false); onNavigateRoot(AppRoute.Favorites) })
                    AppMenuItem(text = { Text("Recordings") }, onClick = { setMoreMenuVisible(false); onNavigateRoot(AppRoute.Recordings) })
                    AppMenuItem(text = { Text("Providers") }, onClick = { setMoreMenuVisible(false); onNavigateRoot(AppRoute.Providers) })
                    AppMenuItem(text = { Text("Settings") }, onClick = { setMoreMenuVisible(false); onNavigateRoot(AppRoute.Settings) })
                }
            }
        }
    }
}

@Composable
private fun RouteContent(
    state: AppUiState,
    viewModel: AppViewModel,
    requestNotificationPermissionForRecording: () -> Unit,
) {
    val providerLabels = remember(state.providers) {
        state.providers.associate { provider -> provider.id to provider.name }
    }
    FootballFixtureRefreshEffect(state, viewModel)
    when (val route = state.route) {
        AppRoute.Home -> HomeScreen(state, viewModel)
        is AppRoute.Library -> if (
            route.type == ContentType.LIVE && LocalAppDeviceClass.current.isTelevision && state.liveTv.supported != false
        ) {
            LiveTvRoute(state, viewModel)
        } else LibraryScreen(
            state = state.library,
            continuationFeed = state.continuationFeed,
            viewModel = viewModel,
            accountBoundaryEpoch = state.accountBoundaryEpoch,
            kidsViewer = state.kidsViewer,
            browseFeed = state.browseFeed(state.library.type),
            genres = state.libraryGenres[state.library.type],
            footballFixtures = state.footballFixtures,
            previewMode = state.settings.previewMode,
            providerLabels = providerLabels,
            canonicalProviderIds = state.catalogProviderAliases,
            secondStreamActionsAvailable = state.allowsSecondStreamOnAny(state.liveLibraryProviderIds()),
        )
        AppRoute.Sports -> SportsRoute(state, viewModel)
        AppRoute.Guide -> GuideScreen(state.guide, viewModel, requestNotificationPermissionForRecording)
        AppRoute.Search -> SearchScreen(state, viewModel)
        is AppRoute.SearchEditions -> SearchEditionsContent(
            entries = state.searchEditions,
            providerLabels = providerLabels,
            onEntryClick = viewModel::selectSearchResult,
            onBack = { viewModel.back() },
            watchHistory = state.searchEditionsWatchHistory,
        )
        AppRoute.Favorites -> HomeRowsScreen(
            if (LocalAppDeviceClass.current.isTelevision) MY_LIST_LABEL else "Favorites",
            state.homeRows,
            viewModel,
            loading = state.busy,
            programs = state.homePrograms,
            error = state.rowScreenError,
            onRetry = viewModel::retryRowScreen,
            previewMode = state.settings.previewMode,
            resetKey = state.selectedProviderId,
            accountBoundaryEpoch = state.accountBoundaryEpoch,
        )
        AppRoute.Recordings -> RecordingsScreen(state.recordings, viewModel)
        AppRoute.Providers -> ProvidersScreen(state.providers, viewModel)
        is AppRoute.ProviderEditor -> ProviderEditorScreen(state.providerEditor, viewModel)
        AppRoute.Settings -> SettingsScreen(state, viewModel)
        is AppRoute.Details -> DetailsScreen(
            state.details, viewModel, requestNotificationPermissionForRecording, providerLabels = providerLabels,
            secondStreamActionsAvailable = state.allowsSecondStream(state.details.entry?.providerId),
            versionTrackFacts = state.versionTrackFacts,
            subtitleLanguage = state.settings.subtitleLanguage.apiCode,
        )
        AppRoute.Player, AppRoute.MultiView -> Unit
    }
}

@Composable
internal fun ParentalPinDialog(state: AppUiState, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    val latestState by rememberUpdatedState(state)
    val confirm by rememberUpdatedState(onConfirm)
    val dismiss by rememberUpdatedState(onDismiss)
    if (!state.parentalPromptVisible) return
    val owner = state.accountBoundaryEpoch to state.parentalPromptRequestId
    fun ownsPrompt() = latestState.parentalPromptVisible &&
        owner == (latestState.accountBoundaryEpoch to latestState.parentalPromptRequestId)
    key(owner) {
        PinEntryDialog(
            title = "Protected content",
            label = "Parental PIN",
            confirmText = "Unlock",
            onConfirm = { if (ownsPrompt()) confirm(it) },
            onDismiss = { if (ownsPrompt()) dismiss() },
            confirmEnabled = { it.length >= 4 },
            submitting = state.parentalPromptSubmitting,
            errorMessage = state.parentalPromptError,
        )
    }
}

private fun rootMatches(current: AppRoute, target: AppRoute): Boolean = when {
    current is AppRoute.ProviderEditor && target == AppRoute.Providers -> true
    current is AppRoute.Library && target is AppRoute.Library -> current.type == target.type
    else -> current == target
}

internal fun handleTvShortcut(
    event: androidx.compose.ui.input.key.KeyEvent,
    deviceClass: AppDeviceClass,
    route: AppRoute,
    modalActive: Boolean,
    onFocusNavigation: () -> Unit,
    onNavigateRoot: (AppRoute) -> Unit,
): Boolean {
    val nativeEvent = event.nativeKeyEvent
    if (
        shouldConsumeActiveModalTvEscapingKey(
            keyCode = nativeEvent.keyCode,
            action = nativeEvent.action,
            deviceClass = deviceClass,
            modalActive = modalActive,
        ) ||
        shouldConsumeProviderEditorTvEscapingKey(
            keyCode = nativeEvent.keyCode,
            action = nativeEvent.action,
            deviceClass = deviceClass,
            route = route,
            modalActive = modalActive,
        )
    ) {
        return true
    }
    val action = tvShortcutActionFor(event.key, deviceClass, route, modalActive)
        ?: tvShortcutActionFor(nativeEvent.keyCode, deviceClass, route, modalActive)
        ?: return false
    when (oneShotTvKeyDisposition(nativeEvent.action, nativeEvent.repeatCount)) {
        OneShotTvKeyDisposition.Consume -> return true
        OneShotTvKeyDisposition.Ignore -> return false
        OneShotTvKeyDisposition.Invoke -> Unit
    }
    return when (action) {
        TvShortcutAction.Consume -> true
        TvShortcutAction.FocusNavigation -> {
            // Menu on a card opens its actions, as a long press does; elsewhere it reaches the tabs.
            if (!FocusedItemActions.open()) onFocusNavigation()
            true
        }
        is TvShortcutAction.Navigate -> {
            onNavigateRoot(action.route)
            true
        }
    }
}

internal fun shouldConsumeActiveModalTvEscapingKey(
    keyCode: Int,
    action: Int,
    deviceClass: AppDeviceClass,
    modalActive: Boolean,
): Boolean =
    deviceClass.usesSideNavigation &&
        modalActive &&
        (action == android.view.KeyEvent.ACTION_DOWN || action == android.view.KeyEvent.ACTION_UP) &&
        isTvModalEscapingKey(keyCode)

internal fun shouldConsumeProviderEditorTvEscapingKey(
    keyCode: Int,
    action: Int,
    deviceClass: AppDeviceClass,
    route: AppRoute,
    modalActive: Boolean,
): Boolean =
    deviceClass.usesSideNavigation &&
        !modalActive &&
        route is AppRoute.ProviderEditor &&
        (action == android.view.KeyEvent.ACTION_DOWN || action == android.view.KeyEvent.ACTION_UP) &&
        isTvModalEscapingKey(keyCode)

internal sealed interface TvShortcutAction {
    data object Consume : TvShortcutAction
    data object FocusNavigation : TvShortcutAction
    data class Navigate(val route: AppRoute) : TvShortcutAction
}

internal fun tvShortcutActionFor(
    key: Key,
    deviceClass: AppDeviceClass,
    route: AppRoute,
    modalActive: Boolean,
): TvShortcutAction? {
    if (!deviceClass.usesSideNavigation || modalActive) return null
    if (route is AppRoute.ProviderEditor && isTvRootShortcutKey(key)) return TvShortcutAction.Consume
    return when (key) {
        Key.Menu -> TvShortcutAction.FocusNavigation
        Key.Search -> TvShortcutAction.Navigate(AppRoute.Search)
        Key.Guide -> TvShortcutAction.Navigate(AppRoute.Guide)
        Key.Tv -> TvShortcutAction.Navigate(AppRoute.Library(ContentType.LIVE))
        else -> null
    }
}

internal fun tvShortcutActionFor(
    keyCode: Int,
    deviceClass: AppDeviceClass,
    route: AppRoute,
    modalActive: Boolean,
): TvShortcutAction? {
    if (!deviceClass.usesSideNavigation || modalActive) return null
    if (route is AppRoute.ProviderEditor && isTvRootShortcutKeyCode(keyCode)) return TvShortcutAction.Consume
    return when (keyCode) {
        android.view.KeyEvent.KEYCODE_MENU -> TvShortcutAction.FocusNavigation
        android.view.KeyEvent.KEYCODE_SEARCH -> TvShortcutAction.Navigate(AppRoute.Search)
        android.view.KeyEvent.KEYCODE_GUIDE -> TvShortcutAction.Navigate(AppRoute.Guide)
        android.view.KeyEvent.KEYCODE_TV -> TvShortcutAction.Navigate(AppRoute.Library(ContentType.LIVE))
        else -> null
    }
}

private fun isTvRootShortcutKeyCode(keyCode: Int): Boolean =
    keyCode == android.view.KeyEvent.KEYCODE_MENU ||
        keyCode == android.view.KeyEvent.KEYCODE_SEARCH ||
        keyCode == android.view.KeyEvent.KEYCODE_GUIDE ||
        keyCode == android.view.KeyEvent.KEYCODE_TV

internal fun shouldRequestShortcutContentFocus(
    pendingRoute: AppRoute?,
    currentRoute: AppRoute,
    deviceClass: AppDeviceClass,
): Boolean =
    deviceClass.usesSideNavigation && pendingRoute == currentRoute
