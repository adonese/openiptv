package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppShellPolicyTest {
    @Test
    fun televisionProviderSelectorCountsCanonicalSourcesInsteadOfDuplicateProfiles() {
        val canonical = ProviderProfile(id = 7L, name = "My library", type = ProviderType.CATALOG_SERVER)
        val alias = ProviderProfile(id = 8L, name = "Duplicate library", type = ProviderType.CATALOG_SERVER)
        val state = AppUiState(
            providers = listOf(canonical, alias),
            catalogProviderAliases = mapOf(7L to 7L, 8L to 7L),
        )

        assertEquals(listOf(canonical), state.meaningfulProviderOptions())
    }

    @Test
    fun compactNavigationIsHiddenOnChildRoutes() {
        assertFalse(shouldShowCompactNavigation(AppRoute.ProviderEditor()))
        assertFalse(shouldShowCompactNavigation(AppRoute.Details("movie:1")))
    }

    @Test
    fun compactNavigationRemainsAvailableOnRootRoutes() {
        assertTrue(shouldShowCompactNavigation(AppRoute.Home))
        assertTrue(shouldShowCompactNavigation(AppRoute.Settings))
    }

    @Test
    fun personalizedFeedIsSharedOnlyAcrossDiscoveryRoots() {
        assertTrue(AppRoute.Home.supportsPersonalizedFeed())
        assertTrue(AppRoute.Library(ContentType.MOVIE).supportsPersonalizedFeed())
        assertTrue(AppRoute.Library(ContentType.SERIES).supportsPersonalizedFeed())
        assertFalse(AppRoute.Library(ContentType.LIVE).supportsPersonalizedFeed())
        assertFalse(AppRoute.Guide.supportsPersonalizedFeed())
    }

    @Test
    fun televisionProviderEditorReturnRequestsProvidersContentFocus() {
        assertTrue(
            shouldRequestContentFocusAfterRouteRestore(
                previousRoute = AppRoute.ProviderEditor(providerId = 7L),
                restoredRoute = AppRoute.Providers,
                deviceClass = AppDeviceClass.Television,
            ),
        )
        assertFalse(
            shouldRequestContentFocusAfterRouteRestore(
                previousRoute = AppRoute.ProviderEditor(providerId = 7L),
                restoredRoute = AppRoute.Providers,
                deviceClass = AppDeviceClass.Phone,
            ),
        )
        assertFalse(
            shouldRequestContentFocusAfterRouteRestore(
                previousRoute = AppRoute.Settings,
                restoredRoute = AppRoute.Providers,
                deviceClass = AppDeviceClass.Television,
            ),
        )
    }

    @Test
    fun televisionFixtureSearchReturnRequestsItsOriginContentFocus() {
        listOf(
            AppRoute.Sports,
            AppRoute.Home,
            AppRoute.Library(ContentType.LIVE),
        ).forEach { restoredRoute ->
            assertTrue(
                shouldRequestContentFocusAfterRouteRestore(
                    previousRoute = AppRoute.Search,
                    restoredRoute = restoredRoute,
                    deviceClass = AppDeviceClass.Television,
                ),
            )
        }
        assertFalse(
            shouldRequestContentFocusAfterRouteRestore(
                previousRoute = AppRoute.Search,
                restoredRoute = AppRoute.Sports,
                deviceClass = AppDeviceClass.Phone,
            ),
        )
    }

    @Test
    fun televisionTabWalkFromSearchKeepsFocusOnTheTab() {
        listOf(
            AppRoute.Sports,
            AppRoute.Home,
            AppRoute.Library(ContentType.LIVE),
        ).forEach { openedRoute ->
            assertFalse(
                shouldRequestContentFocusAfterRouteRestore(
                    previousRoute = AppRoute.Search,
                    restoredRoute = openedRoute,
                    deviceClass = AppDeviceClass.Television,
                    openedFromNavigation = true,
                ),
            )
        }
    }

    @Test
    fun taskAndAdministrativeRoutesUseContextualTopBars() {
        assertTrue(
            contextualTopBarTitle(
                AppUiState(route = AppRoute.ProviderEditor()),
            ) == "Add provider",
        )
        assertTrue(
            contextualTopBarTitle(
                AppUiState(route = AppRoute.Settings),
            ) == "Settings",
        )
        assertTrue(contextualTopBarTitle(AppUiState(route = AppRoute.Home)) == null)
    }

    @Test
    fun televisionUsesTheRemoteBackButtonInsteadOfASoftAffordance() {
        assertFalse(
            shouldShowSoftBackAffordance(
                canGoBack = true,
                deviceClass = AppDeviceClass.Television,
            ),
        )
        assertTrue(
            shouldShowSoftBackAffordance(
                canGoBack = true,
                deviceClass = AppDeviceClass.Phone,
            ),
        )
        assertFalse(
            shouldShowSoftBackAffordance(
                canGoBack = false,
                deviceClass = AppDeviceClass.Wide,
            ),
        )
    }
}
