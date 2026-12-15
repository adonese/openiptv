package dev.mohamed.openiptv.ui

import android.util.Log
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeriesVersionsNavigationUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun openingAnotherProviderAndBackTwiceRestoresTheSeasonAndExactSourceRow() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        runBlocking(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val remote = DeviceRemote.create()
        val showApp = mutableStateOf(true)
        try {
            val entries = seedCatalog(app, providers)
            val source = entries.first()
            val other = entries.last()
            val viewModel = AppViewModel(app)
            store.put("series-versions-navigation", viewModel)
            remote.useLandscape(compose)
            remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.setContent {
                if (showApp.value) {
                    OpenIptvApp(viewModel = viewModel, inPictureInPicture = false, enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television)
                }
            }
            compose.waitUntil(timeoutMillis = 15_000) { viewModel.state.value.initialized }
            compose.runOnIdle {
                viewModel.navigateRoot(AppRoute.Library(ContentType.SERIES))
                viewModel.openDetails(source.id)
            }
            waitForSeries(viewModel, source, other)
            compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
            compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).performClick().assertIsSelected()
            val sourceRow = SeriesVersionsTestTags.row(other.id)
            // TV split view: other versions open in a side panel from the More menu.
            compose.onNodeWithTag(DetailsTestTags.SeriesMoreAction)
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
                .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag(DetailsTestTags.OtherVersionsAction).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction)
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.waitUntilFocused(DetailsTestTags.OtherVersionsAction)
            compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction)
                .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

            repeat(2) { round ->
                compose.waitUntilFocused(sourceRow)
                val before = compose.onNodeWithTag(sourceRow).fetchSemanticsNode().boundsInRoot
                observeVersionPosition("beforeCenter", sourceRow, before.toString())
                compose.onNodeWithTag(sourceRow).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
                waitForSeries(viewModel, other, source)
                assertEquals(other.providerId, viewModel.state.value.details.entry?.providerId)
                assertEquals(other.remoteId, viewModel.state.value.details.entry?.remoteId)
                compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
                compose.dispatchAndroidBack()
                waitForSeries(viewModel, source, other)
                compose.waitUntilFocused(sourceRow)
                compose.onNodeWithTag(sourceRow).assertIsDisplayed().assertIsFocused()
                val restored = compose.onNodeWithTag(sourceRow).fetchSemanticsNode().boundsInRoot
                observeVersionPosition("afterBack", sourceRow, restored.toString())
                assertEquals("Back must retain the source row position in round $round", before.top, restored.top, 2f)
                assertEquals(before.left, restored.left, 2f)
                assertEquals(source.providerId, viewModel.state.value.details.entry?.providerId)
                assertEquals(setOf(source.id), viewModel.detailsMediaIdsInBackStack())
                captureUiUxScreen("series-versions-real-shell-back-$round")
                compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsSelected()
            }
            // Back inside the panel closes it and returns to More; the next Back leaves.
            compose.onNodeWithTag(sourceRow).pressRemoteKey(NativeKeyEvent.KEYCODE_BACK, compose)
            compose.waitUntilFocused(DetailsTestTags.SeriesMoreAction)
            assertEquals(AppRoute.Details(source.id), viewModel.state.value.route)
            compose.dispatchAndroidBack()
            compose.waitUntil(timeoutMillis = 5_000) {
                viewModel.state.value.route == AppRoute.Library(ContentType.SERIES)
            }
            assertTrue(viewModel.detailsMediaIdsInBackStack().isEmpty())
        } finally {
            // Unmount collectors and loading animations before clearing their ViewModel.
            compose.runOnUiThread { showApp.value = false }
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
            runBlocking { providers.forEach { repository.deleteProvider(it) } }
            repository.settings.update { originalSettings }
            remote.restoreNaturalOrientation(compose)
        }
    }

    private fun observeVersionPosition(phase: String, rowTag: String, recordedRow: String) {
        val list = compose.onNodeWithTag(SeriesVersionsTestTags.Panel).fetchSemanticsNode()
        val row = compose.onNodeWithTag(rowTag).fetchSemanticsNode()
        Log.i("VersionPositionFixture", "$phase recordedRowPx=$recordedRow listPx=${list.boundsInRoot} " +
            "listLayoutPx=${list.layoutInfo.width}x${list.layoutInfo.height} currentRowPx=${row.boundsInRoot} " +
            "rowLayoutPx=${row.layoutInfo.width}x${row.layoutInfo.height}")
    }

    private fun waitForSeries(viewModel: AppViewModel, selected: MediaEntry, alternative: MediaEntry) {
        compose.waitUntil(timeoutMillis = 15_000) {
            val state = viewModel.state.value
            state.route == AppRoute.Details(selected.id) && state.details.entry?.id == selected.id &&
                state.details.series?.seasons?.get(2)?.size == 2 && !state.details.seriesVersionsLoading &&
                state.details.seriesVersions.any { it.id == alternative.id }
        }
    }

    private fun seedCatalog(app: OpenIptvApplication, createdProviders: MutableList<Long>): List<MediaEntry> = runBlocking {
        val repository = app.container.repository
        repository.settings.update { it.copy(previewMode = PreviewMode.OFF, lastSelectedProviderId = null) }
        repository.providersSnapshot().filter { it.name.startsWith(PROVIDER_PREFIX) }
            .forEach { repository.deleteProvider(it.id) }
        listOf("North", "South").mapIndexed { index, label ->
            val providerId = repository.saveProvider(
                ProviderProfile(name = "$PROVIDER_PREFIX $label", type = ProviderType.M3U),
                ProviderSecrets(), syncImmediately = false,
            ).providerId.also { createdProviders.add(it) }
            val remoteId = "version-$index"
            val entry = MediaEntry("$providerId:series:$remoteId", providerId, remoteId, ContentType.SERIES,
                name = if (index == 0) "AR-SUBS - Series versions journey fixture (2004)" else "Series versions journey fixture (2004)",
                year = 2004,
                plot = "Two libraries carry the same series. The selected season must survive provider navigation.")
            repository.database.replaceCatalog(providerId = providerId, categories = emptyList(), media = listOf(entry))
            val seasons = (1..2).associateWith { season ->
                (1..2).map { number ->
                    Episode("$providerId:episode:$remoteId-$season-$number", providerId, remoteId, season, number,
                        "Season $season episode $number", "https://example.invalid/$remoteId-$season-$number.mp4")
                }
            }
            repository.database.upsertSeriesEpisodes(entry, seasons)
            entry
        }
    }

    private companion object {
        const val PROVIDER_PREFIX = "Series versions navigation test"
    }
}
