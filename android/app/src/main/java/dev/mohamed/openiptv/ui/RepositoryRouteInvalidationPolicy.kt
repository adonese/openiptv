package dev.mohamed.openiptv.ui

internal enum class RepositoryRouteInvalidation {
    CATALOG,
    PERSONALIZATION,
    RECORDINGS,
}

/**
 * Limits background database invalidations to routes that actually render the affected data.
 * In particular, guide navigation must not restart because playback progress was checkpointed.
 */
internal fun shouldRefreshRouteForRepositoryInvalidation(
    route: AppRoute,
    invalidation: RepositoryRouteInvalidation,
): Boolean = when (invalidation) {
    RepositoryRouteInvalidation.CATALOG -> when (route) {
        is AppRoute.ProviderEditor, AppRoute.Player, AppRoute.MultiView -> false
        else -> true
    }
    RepositoryRouteInvalidation.PERSONALIZATION -> when (route) {
        // Details reconciles changed cached matching evidence without reloading its episode
        // queue; progress and favorite mutations still apply directly and preserve focus.
        AppRoute.Home,
        is AppRoute.Library,
        AppRoute.Search,
        is AppRoute.SearchEditions,
        is AppRoute.Details,
        AppRoute.Favorites,
        -> true
        else -> false
    }
    RepositoryRouteInvalidation.RECORDINGS ->
        route == AppRoute.Recordings || route == AppRoute.Settings
}
