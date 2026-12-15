package dev.mohamed.openiptv.ui

import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FavoritesProgramEnrichmentTest {
    @Test
    fun openingFavoritesPublishesChannelsAndMoviesBeforeOptionalProgrammeResponse() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val store = ViewModelStore()
        val server = HeldVersionsServer(holdResponses = false, holdProgramResponses = true)
        var providerId: Long? = null
        try {
            val entries = withContext(Dispatchers.IO) {
                val id = repository.saveProvider(
                    ProviderProfile(name = "Favorite programme independence fixture",
                        type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providerId = it }
                val favorites = listOf(ContentType.LIVE, ContentType.MOVIE).map { type ->
                    val remoteId = "favorite-${type.name.lowercase()}"
                    MediaEntry("$id:${type.name.lowercase()}:$remoteId", id, remoteId, type,
                        name = "Saved favorite ${type.name}", streamUrl = "https://favorites.invalid/$remoteId.mp4",
                        metadata = mapOf(
                            CatalogServerProviderClient.METADATA_SERVER_ID to "910057:${type.name.lowercase()}:$remoteId",
                            CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "910057",
                        ))
                }
                repository.database.replaceCatalog(id, emptyList(), favorites)
                favorites.forEach { assertTrue(repository.database.toggleFavorite(it.id)) }
                // A blank search does not start an unrelated Home programme request.
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF,
                    startupPreference = StartupScreenPreference.SEARCH, lastSelectedProviderId = id) }
                favorites
            }
            lateinit var active: AppViewModel
            instrumentation.runOnMainSync {
                active = AppViewModel(app).also { store.put("favorites-programmes", it) }
            }
            withTimeout(15_000L) { active.state.first { it.initialized && it.route == AppRoute.Search } }

            instrumentation.runOnMainSync { active.navigateRoot(AppRoute.Favorites) }
            withTimeout(5_000L) { server.programsEntered.await() }

            // Read while the request is proven to be inside the server gate. The old ordering
            // has entered that same gate with busy=true and no favorite rows published.
            val visible = active.state.value
            assertFalse(server.programsResponseReleased.get())
            assertTrue(server.programsWaitingRequests.get() > 0)
            assertEquals(AppRoute.Favorites, visible.route)
            assertEquals(providerId, visible.selectedProviderId)
            assertFalse("Optional programme data must not own the favorites spinner", visible.busy)
            assertNull(visible.rowScreenError)
            assertEquals(entries.map(MediaEntry::id).toSet(), visible.homeRows.flatMap(HomeRow::items).map(MediaEntry::id).toSet())
            assertTrue(visible.homeRows.flatMap(HomeRow::items).all(MediaEntry::favorite))

            // Leaving the screen must not require completion of the optional request either.
            instrumentation.runOnMainSync { active.navigateRoot(AppRoute.Search) }
            assertEquals(AppRoute.Search, active.state.value.route)
            assertFalse(server.programsResponseReleased.get())
        } finally {
            server.release()
            try {
                instrumentation.runOnMainSync { store.clear() }
                withContext(Dispatchers.IO) { providerId?.let { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                server.close()
            }
        }
    }
}
