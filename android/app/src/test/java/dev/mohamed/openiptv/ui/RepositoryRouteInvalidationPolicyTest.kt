package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryRouteInvalidationPolicyTest {
    @Test
    fun guideNeverReloadsForProgressFavoritesOrRecordingWrites() {
        assertFalse(
            shouldRefreshRouteForRepositoryInvalidation(
                AppRoute.Guide,
                RepositoryRouteInvalidation.PERSONALIZATION,
            ),
        )
        assertFalse(
            shouldRefreshRouteForRepositoryInvalidation(
                AppRoute.Guide,
                RepositoryRouteInvalidation.RECORDINGS,
            ),
        )
        assertTrue(
            shouldRefreshRouteForRepositoryInvalidation(
                AppRoute.Guide,
                RepositoryRouteInvalidation.CATALOG,
            ),
        )
    }

    @Test
    fun personalizationReloadsOnlyRoutesThatRenderPersonalizedMediaState() {
        val affected = listOf(
            AppRoute.Home,
            AppRoute.Library(ContentType.LIVE),
            AppRoute.Library(ContentType.MOVIE),
            AppRoute.Search,
            AppRoute.SearchEditions("series"),
            AppRoute.Details("media"),
            AppRoute.Favorites,
        )
        affected.forEach { route ->
            assertTrue(
                route.toString(),
                shouldRefreshRouteForRepositoryInvalidation(
                    route,
                    RepositoryRouteInvalidation.PERSONALIZATION,
                ),
            )
        }

        val unaffected = listOf(
            AppRoute.Guide,
            AppRoute.Recordings,
            AppRoute.Providers,
            AppRoute.ProviderEditor(),
            AppRoute.Settings,
            AppRoute.Player,
            AppRoute.MultiView,
        )
        unaffected.forEach { route ->
            assertFalse(
                route.toString(),
                shouldRefreshRouteForRepositoryInvalidation(
                    route,
                    RepositoryRouteInvalidation.PERSONALIZATION,
                ),
            )
        }
    }

    @Test
    fun catalogDoesNotRestartPlaybackOrEditorRoutes() {
        assertFalse(
            shouldRefreshRouteForRepositoryInvalidation(
                AppRoute.Player,
                RepositoryRouteInvalidation.CATALOG,
            ),
        )
        assertFalse(
            shouldRefreshRouteForRepositoryInvalidation(
                AppRoute.MultiView,
                RepositoryRouteInvalidation.CATALOG,
            ),
        )
        assertFalse(
            shouldRefreshRouteForRepositoryInvalidation(
                AppRoute.ProviderEditor(),
                RepositoryRouteInvalidation.CATALOG,
            ),
        )
    }
}
