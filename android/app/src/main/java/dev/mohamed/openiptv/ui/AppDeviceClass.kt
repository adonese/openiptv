package dev.mohamed.openiptv.ui

import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class AppDeviceClass {
    Phone,
    Wide,
    Television,
}

internal val LocalAppDeviceClass = staticCompositionLocalOf { AppDeviceClass.Phone }
// The selected television navigation item owns this requester. Route controls use it as their
// explicit Up destination instead of relying on geometric focus search, which can otherwise land
// on Home simply because it is the left-most tab.
internal val LocalTelevisionNavigationFocusRequester =
    staticCompositionLocalOf<FocusRequester?> { null }
// This value changes for every side-navigation -> content hand-off, so consumers must be
// invalidated individually without replacing the whole provided subtree.
internal val LocalContentFocusSignal = compositionLocalOf { 0 }
internal val LocalRouteModalActive = staticCompositionLocalOf<(Boolean) -> Unit> { {} }
internal val LocalRouteModalState = staticCompositionLocalOf<RouteModalState?> { null }

/**
 * Route-local modal depth plus synchronous visibility notifications.
 *
 * Reading [isActive] from composition keeps the root shortcut gate reactive. Preview owners use
 * [observe] so audio is silenced in the same modal lifecycle callback instead of waiting for a
 * follow-up recomposition. Edge-triggered notifications also keep nested route modals balanced.
 */
@Stable
internal class RouteModalState {
    var depth by mutableIntStateOf(0)
        private set

    val isActive: Boolean
        get() = depth > 0

    private val observers = LinkedHashMap<Any, (Boolean) -> Unit>()

    fun onModalActiveChange(modalActive: Boolean) {
        val wasActive = isActive
        depth = (depth + if (modalActive) 1 else -1).coerceAtLeast(0)
        if (isActive != wasActive) {
            observers.values.toList().forEach { observer -> observer(isActive) }
        }
    }

    fun observe(observer: (Boolean) -> Unit): () -> Unit {
        val registration = Any()
        observers[registration] = observer
        observer(isActive)
        return { observers.remove(registration) }
    }
}

/** One edge-deduplicated modal contribution, used by owners which report aggregate visibility. */
@Stable
internal class RouteModalContribution(private val destination: RouteModalState) {
    var isActive by mutableStateOf(false)
        private set

    fun update(active: Boolean) {
        if (isActive == active) return
        isActive = active
        destination.onModalActiveChange(active)
    }

    fun close() {
        update(false)
    }
}

@Composable
internal fun RouteModalActiveEffect(active: Boolean = true) {
    if (!active) return
    val onActiveChange = LocalRouteModalActive.current
    DisposableEffect(onActiveChange) {
        onActiveChange(true)
        onDispose { onActiveChange(false) }
    }
}

internal val AppDeviceClass.usesSideNavigation: Boolean
    get() = this != AppDeviceClass.Phone

internal val AppDeviceClass.isTelevision: Boolean
    get() = this == AppDeviceClass.Television

internal val AppDeviceClass.contentHorizontalPadding: Dp
    get() = when (this) {
        AppDeviceClass.Television -> 0.dp
        AppDeviceClass.Wide -> 24.dp
        AppDeviceClass.Phone -> 12.dp
    }

internal val AppDeviceClass.topBarHorizontalPadding: Dp
    get() = when (this) {
        AppDeviceClass.Television -> 40.dp
        AppDeviceClass.Wide -> 24.dp
        AppDeviceClass.Phone -> 12.dp
    }

internal val AppDeviceClass.appShellHorizontalPadding: Dp
    get() = when (this) {
        AppDeviceClass.Television -> 0.dp
        AppDeviceClass.Wide,
        AppDeviceClass.Phone -> 0.dp
    }

internal val AppDeviceClass.appShellVerticalPadding: Dp
    get() = when (this) {
        AppDeviceClass.Television -> 0.dp
        AppDeviceClass.Wide,
        AppDeviceClass.Phone -> 0.dp
    }

internal val AppDeviceClass.sideNavigationWidth: Dp
    get() = when (this) {
        AppDeviceClass.Television -> 232.dp
        AppDeviceClass.Wide -> 205.dp
        AppDeviceClass.Phone -> 0.dp
    }

@Composable
internal fun rememberAppDeviceClass(): AppDeviceClass {
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val windowInfo = LocalWindowInfo.current
    val uiModeType = configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
    val hasLeanback = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    val television = uiModeType == Configuration.UI_MODE_TYPE_TELEVISION || hasLeanback
    val windowWidth = with(density) { windowInfo.containerSize.width.toDp() }
    return when {
        television -> AppDeviceClass.Television
        windowWidth >= 840.dp -> AppDeviceClass.Wide
        else -> AppDeviceClass.Phone
    }
}
