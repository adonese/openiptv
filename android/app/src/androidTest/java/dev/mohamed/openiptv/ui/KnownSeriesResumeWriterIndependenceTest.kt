package dev.mohamed.openiptv.ui

import android.util.Log
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KnownSeriesResumeWriterIndependenceTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun feedKnownResumeOpensPlayerWhileTheCachedSeriesSnapshotWaitsForADatabaseWriter() = runBlocking {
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
            repository.settings.update { it.copy(previewMode = PreviewMode.OFF,
                useExternalPlayer = false, lastSelectedProviderId = null) }
            repository.saveProvider(ProviderProfile(name = "Known Resume writer fixture",
                type = ProviderType.CATALOG_SERVER, serverUrl = "http://127.0.0.1:1"),
                ProviderSecrets(), syncImmediately = false).providerId
        }
        val root = MediaEntry("$providerId:series:known", providerId, "known", ContentType.SERIES,
            name = "Known Resume writer fixture", year = 2024, metadata = mapOf(
                CatalogServerProviderClient.METADATA_SERVER_ID to "910046:series:known",
                CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "910046"))
        val episode = Episode("$providerId:episode:known-1", providerId, root.remoteId,
            1, 1, "Saved episode", "https://known-resume.invalid/episode.mp4", durationMs = 120_000L)
        val store = ViewModelStore()
        val mounted = mutableStateOf(true)
        var contentMounted = false
        val release = CountDownLatch(1)
        val writerFailure = AtomicReference<Throwable?>()
        var holder: Thread? = null
        try {
            withContext(Dispatchers.IO) {
                repository.database.replaceCatalog(providerId, emptyList(), listOf(root))
                repository.database.upsertSeriesEpisodes(root, mapOf(1 to listOf(episode)),
                    completeSnapshot = false)
                requireNotNull(repository.database.updateHistory(episode.id, 55_000L, 120_000L, false))
            }
            lateinit var active: AppViewModel
            instrumentation.runOnMainSync {
                active = AppViewModel(app).also { store.put("known-resume-writer", it) }
            }
            withTimeout(15_000L) { active.state.first { it.initialized } }
            instrumentation.runOnMainSync {
                active.selectProvider(providerId)
                active.navigateRoot(AppRoute.Home)
            }
            val loaded = withTimeout(15_000L) {
                active.state.first { state -> state.initialized &&
                    state.continuationFeed.sections.any { section ->
                        section.items.any { it.parentSeries?.id == root.id && it.episode?.id == episode.id }
                    }
                }
            }
            assertNull("No prior Details queue may satisfy this regression", loaded.details.series)
            assertTrue(loaded.providers.any { it.id == providerId && it.enabled })
            val held = CountDownLatch(1)
            holder = Thread({
                try {
                    val db = repository.database.writableDatabase
                    db.beginTransaction()
                    try {
                        db.execSQL("UPDATE providers SET name=name WHERE id=?", arrayOf<Any>(providerId))
                        held.countDown()
                        check(release.await(45, TimeUnit.SECONDS)) { "Writer was not explicitly released" }
                    } finally {
                        // Roll back the fixture's no-op write; no catalog/progress state changes.
                        db.endTransaction()
                    }
                } catch (error: Throwable) {
                    writerFailure.set(error)
                    held.countDown()
                }
            }, "known-resume-database-writer").apply { start() }
            assertTrue(held.await(5, TimeUnit.SECONDS))
            assertNull(writerFailure.get())
            val snapshotEntered = CountDownLatch(1)
            val snapshot = async(Dispatchers.IO) {
                snapshotEntered.countDown()
                repository.database.cachedSeriesDetails(root.id)
            }
            try {
                assertTrue(snapshotEntered.await(5, TimeUnit.SECONDS))
                delay(100L)
                assertFalse("The real snapshot transaction must wait for the held writer", snapshot.isCompleted)
                instrumentation.runOnMainSync { active.openDetails(root.id) }
                val opened = active.awaitWriterPhase("saved Resume publication") {
                    it.route == AppRoute.Details(root.id) && it.details.series?.preferredEpisode()?.id == episode.id
                }
                assertEquals(55_000L, opened.details.series?.preferredEpisode()?.resumePositionMs)
                assertFalse(opened.details.seriesQueueComplete)
                assertTrue(opened.details.seriesLoading)
                assertEquals(1L, release.count)
                assertFalse(snapshot.isCompleted)
                compose.setContent {
                    if (mounted.value) {
                        val state by active.state.collectAsState()
                        CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                            OpenIptvTheme(dynamic = false) { DetailsScreen(state.details, active) }
                        }
                    }
                }
                contentMounted = true
                compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
                    .assertIsDisplayed().assertIsEnabled().assertTextEquals("Resume S1 E1").performClick()
                val playing = requireNotNull(active.awaitWriterPhase("Resume click to Player") {
                    it.route == AppRoute.Player && it.currentPlayback?.mediaId == episode.id
                }.currentPlayback)
                assertEquals(episode.streamUrl, playing.uri)
                assertEquals(root.id, playing.parentSeriesMediaId)
                assertEquals(45_000L, playing.startPositionMs)
                assertEquals(55_000L, playing.resumeCheckpointMs)
                assertEquals(listOf(episode.id), playing.episodeQueue.map(Episode::id))
                assertFalse(playing.episodeQueueComplete)
                assertEquals(root.id, playing.progressSourceSnapshot?.rootMediaId)
                assertEquals(repository.personalizationBoundary.value.namespace, playing.progressAccountNamespace)
                assertEquals("Playback must be prepared before writer release", 1L, release.count)
                assertFalse(snapshot.isCompleted)
                assertNull(writerFailure.get())
            } finally {
                release.countDown()
                holder?.join(5_000L)
                snapshot.await()
            }
        } finally {
            release.countDown()
            holder?.join(5_000L)
            if (contentMounted) compose.runOnIdle { mounted.value = false }
            instrumentation.runOnMainSync { store.clear(); PlaybackRuntime.clear() }
            withContext(Dispatchers.IO) {
                repository.deleteProvider(providerId)
                repository.settings.update { settings }
            }
        }
        assertNull(writerFailure.get())
    }

    private suspend fun AppViewModel.awaitWriterPhase(
        phase: String,
        predicate: (AppUiState) -> Boolean,
    ): AppUiState {
        val result = withTimeoutOrNull(5_000L) { state.first(predicate) }
        if (result != null) {
            Log.i("KnownResumeWriter", "Completed: $phase")
            return result
        }
        Thread.getAllStackTraces().filter { (thread, stack) ->
            thread.name == "main" || stack.any {
                it.className.startsWith("android.database") ||
                    it.className.startsWith("dev.mohamed.openiptv")
            }
        }.forEach { (thread, stack) ->
            Log.e("KnownResumeWriter", "$phase: ${thread.name} ${thread.state}" +
                System.lineSeparator() + stack.joinToString(System.lineSeparator()))
        }
        val current = state.value
        throw AssertionError("$phase did not finish before releasing the database writer; " +
            "route=${current.route}, savedEpisode=${current.details.series?.preferredEpisode()?.id}, " +
            "playback=${current.currentPlayback?.mediaId}, message=${current.message?.text}")
    }
}
