package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.StartupScreen
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StartupRestoreStateTest {
    @Test
    fun startupScreenMapsToRootRoute() {
        assertEquals(AppRoute.Home, StartupScreen.HOME.toAppRoute())
        assertEquals(AppRoute.Library(ContentType.LIVE), StartupScreen.LIVE.toAppRoute())
        assertEquals(AppRoute.Library(ContentType.MOVIE), StartupScreen.MOVIES.toAppRoute())
        assertEquals(AppRoute.Library(ContentType.SERIES), StartupScreen.SERIES.toAppRoute())
        assertEquals(AppRoute.Guide, StartupScreen.GUIDE.toAppRoute())
        assertEquals(AppRoute.Search, StartupScreen.SEARCH.toAppRoute())
        assertEquals(AppRoute.Favorites, StartupScreen.FAVORITES.toAppRoute())
        assertEquals(AppRoute.Recordings, StartupScreen.RECORDINGS.toAppRoute())
        assertEquals(AppRoute.Providers, StartupScreen.PROVIDERS.toAppRoute())
        assertEquals(AppRoute.Settings, StartupScreen.SETTINGS.toAppRoute())
    }

    @Test
    fun rootRoutesMapToStartupScreen() {
        assertEquals(StartupScreen.HOME, AppRoute.Home.toStartupScreen())
        assertEquals(StartupScreen.LIVE, AppRoute.Library(ContentType.LIVE).toStartupScreen())
        assertEquals(StartupScreen.MOVIES, AppRoute.Library(ContentType.MOVIE).toStartupScreen())
        assertEquals(StartupScreen.SERIES, AppRoute.Library(ContentType.SERIES).toStartupScreen())
        assertEquals(StartupScreen.GUIDE, AppRoute.Guide.toStartupScreen())
        assertEquals(StartupScreen.SEARCH, AppRoute.Search.toStartupScreen())
        assertEquals(StartupScreen.FAVORITES, AppRoute.Favorites.toStartupScreen())
        assertEquals(StartupScreen.RECORDINGS, AppRoute.Recordings.toStartupScreen())
        assertEquals(StartupScreen.PROVIDERS, AppRoute.Providers.toStartupScreen())
        assertEquals(StartupScreen.SETTINGS, AppRoute.Settings.toStartupScreen())
    }

    @Test
    fun transientRoutesAreNotSavedAsStartupScreens() {
        assertNull(AppRoute.ProviderEditor(providerId = 10L).toStartupScreen())
        assertNull(AppRoute.Details(mediaId = "1:movie:2").toStartupScreen())
        assertNull(AppRoute.Player.toStartupScreen())
        assertNull(AppRoute.MultiView.toStartupScreen())
        assertNull(AppRoute.Library(ContentType.EPISODE).toStartupScreen())
    }

    @Test
    fun replacingTopRouteKeepsPreviousBackTarget() {
        val stack = listOf(AppRoute.Details(mediaId = "1:live:2"), AppRoute.Player)

        assertEquals(
            listOf(AppRoute.Details(mediaId = "1:live:2"), AppRoute.MultiView),
            stack.withTopRouteReplaced(AppRoute.MultiView),
        )
        assertEquals(listOf(AppRoute.MultiView), emptyList<AppRoute>().withTopRouteReplaced(AppRoute.MultiView))
    }

    @Test
    fun restoredProviderMustStillExistAndBeEnabled() {
        val settings = AppSettings(lastSelectedProviderId = 2L)
        val providers = listOf(
            provider(1L, enabled = true),
            provider(2L, enabled = true),
            provider(3L, enabled = false),
        )

        assertEquals(2L, settings.restoredProviderId(providers))
        assertNull(settings.copy(lastSelectedProviderId = 3L).restoredProviderId(providers))
        assertNull(settings.copy(lastSelectedProviderId = 99L).restoredProviderId(providers))
        assertNull(settings.copy(lastSelectedProviderId = null).restoredProviderId(providers))
    }

    @Test
    fun startupPreferenceDefaultsToLastOpenedRootRoute() {
        val settings = AppSettings(
            startupPreference = StartupScreenPreference.LAST_OPENED,
            lastRootScreen = StartupScreen.GUIDE,
        )

        assertEquals(AppRoute.Guide, settings.startupRoute())
    }

    @Test
    fun fixedStartupPreferenceOverridesLastOpenedRoute() {
        val settings = AppSettings(
            startupPreference = StartupScreenPreference.LIVE,
            lastRootScreen = StartupScreen.SETTINGS,
        )

        assertEquals(AppRoute.Library(ContentType.LIVE), settings.startupRoute())
        assertEquals(AppRoute.Search, settings.copy(startupPreference = StartupScreenPreference.SEARCH).startupRoute())
    }

    private fun provider(id: Long, enabled: Boolean): ProviderProfile =
        ProviderProfile(id = id, name = "Provider $id", type = ProviderType.M3U, enabled = enabled)
}
