package dev.mohamed.openiptv.ui

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.PersonalizationInteractionType
import dev.mohamed.openiptv.data.PersonalizationScope
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.pendingPersonalizationInteractions
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecommendationDetailsIndependenceTest {
    @Test
    fun cachedRecommendedShowOpensWithSavedResumeBeforeItsDetailsSignalCanPersist() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, repository.personalizationBoundary.value.namespace)
        val settings = repository.settings.settings.value
        val providerId = withContext(Dispatchers.IO) {
            repository.settings.update { it.copy(previewMode = PreviewMode.OFF) }
            repository.saveProvider(ProviderProfile(name = "Held details signal fixture",
                type = ProviderType.CATALOG_SERVER, serverUrl = "http://127.0.0.1:1"),
                ProviderSecrets(), syncImmediately = false).providerId
        }
        val root = MediaEntry("$providerId:series:details", providerId, "details", ContentType.SERIES,
            name = "Held details signal", year = 2024, metadata = mapOf(
                CatalogServerProviderClient.METADATA_SERVER_ID to "910045:series:details",
                CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "910045"))
        val episode = Episode("$providerId:episode:details-1-1", providerId, root.remoteId,
            1, 1, "Saved episode", "https://details-signal.invalid/episode.mp4", durationMs = 120_000L)
        val item = FeedItem(id = "$providerId:held-details-item", continuationType = FeedContinuationType.START,
            media = root, canonicalWorkId = "held-details-work", deliveryId = "held-details-delivery",
            personalizationNamespace = LEGACY_PERSONALIZATION_NAMESPACE)
        val store = ViewModelStore()
        val release = CountDownLatch(1)
        var holder: Thread? = null
        val snapshot = AtomicReference<AppUiState?>()
        try {
            try {
                withContext(Dispatchers.IO) {
                    repository.database.replaceCatalog(providerId, emptyList(), listOf(root))
                    repository.database.upsertSeriesEpisodes(root, mapOf(1 to listOf(episode)))
                    repository.database.updateHistory(episode.id, 55_000L, 120_000L, false)
                }
                lateinit var active: AppViewModel
                instrumentation.runOnMainSync {
                    active = AppViewModel(app).also { store.put("held-details-signal", it) }
                }
                withTimeout(15_000L) { active.state.first { it.initialized } }
                instrumentation.runOnMainSync { active.openDetails(root.id) }
                withTimeout(15_000L) {
                    active.state.first { it.details.entry?.id == root.id &&
                        it.details.series?.preferredEpisode()?.id == episode.id && !it.details.loading }
                }
                // Retain a known, playable show as the user returns to the Home recommendation.
                instrumentation.runOnMainSync { active.navigateRoot(AppRoute.Home) }
                val field = IptvRepository::class.java.getDeclaredField("personalizationAccountLock")
                    .apply { isAccessible = true }
                val lock = requireNotNull(field.get(repository))
                val held = CountDownLatch(1)
                holder = Thread({ synchronized(lock) {
                    held.countDown()
                    release.await(10, TimeUnit.SECONDS)
                } }, "details-signal-account-lock-holder").apply { start() }
                assertTrue(held.await(2, TimeUnit.SECONDS))
                val captured = CountDownLatch(1)
                val main = Handler(Looper.getMainLooper())
                main.post {
                    active.requestOpenFeedItemDetails(item)
                    main.post {
                        snapshot.set(active.state.value)
                        captured.countDown()
                    }
                }
                assertTrue("Details navigation must leave Main responsive", captured.await(2, TimeUnit.SECONDS))
            } finally {
                release.countDown()
                holder?.join(5_000L)
            }
            val opened = requireNotNull(snapshot.get())
            assertEquals("Optional details telemetry must not gate navigation", AppRoute.Details(root.id), opened.route)
            assertEquals(root.id, opened.details.entry?.id)
            assertFalse(opened.details.loading)
            assertEquals(episode.id, opened.details.series?.preferredEpisode()?.id)
            assertEquals(55_000L, opened.details.series?.preferredEpisode()?.resumePositionMs)
            assertEquals(item.deliveryId, opened.details.recommendationOrigin?.deliveryId)
            val scope = PersonalizationScope(providerId, LEGACY_PERSONALIZATION_NAMESPACE)
            val events = withContext(Dispatchers.IO) {
                withTimeout(5_000L) {
                    var pending = repository.database.pendingPersonalizationInteractions(scope)
                    while (pending.isEmpty()) {
                        delay(25L)
                        pending = repository.database.pendingPersonalizationInteractions(scope)
                    }
                    pending.map { it.event.type }
                }
            }
            assertEquals(listOf(PersonalizationInteractionType.DETAILS_OPEN), events)
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            withContext(Dispatchers.IO) {
                repository.deleteProvider(providerId)
                repository.settings.update { settings }
            }
        }
    }
}
