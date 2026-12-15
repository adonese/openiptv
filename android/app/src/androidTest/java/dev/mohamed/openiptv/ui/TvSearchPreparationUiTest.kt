package dev.mohamed.openiptv.ui

import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvSearchPreparationUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun productionSearchPreparesTitlesOffMainAndKeepsTheShellResponsive() =
        assertSearchPreparation(AppDeviceClass.Television)

    @Test
    fun phoneSearchPreparesTitlesOffMainAndKeepsTheShellResponsive() =
        assertSearchPreparation(AppDeviceClass.Phone)

    private fun assertSearchPreparation(deviceClass: AppDeviceClass) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parsedOnMain = AtomicBoolean(false)
        val shellClicks = AtomicInteger(0)
        val selectedVersions = AtomicReference<List<String>>()
        val metadata = heldPresentationMetadata(started, release, parsedOnMain)
        val entries = listOf(
            movie("prepared-first", "EN - Prepared search movie (2026)", metadata),
            movie("prepared-second", "FR - Prepared search movie (2026)", metadata),
        )
        try {
            compose.setContent {
                OpenIptvTheme(dynamic = false) {
                    CompositionLocalProvider(LocalAppDeviceClass provides deviceClass) {
                        KeepScreenOnForTest()
                        Column {
                            TextButton(
                                onClick = { shellClicks.incrementAndGet() },
                                modifier = Modifier.testTag(SHELL_TAG),
                            ) { Text("Shell action") }
                            SearchContent(
                                state = searchState(entries), onSearchQueryChange = {}, onEntryClick = {},
                                onOpenEditions = { selectedVersions.set(it.map(MediaEntry::id)) },
                            )
                        }
                    }
                }
            }
            assertTrue("Production SearchContent title processing must start", started.await(3, TimeUnit.SECONDS))
            assertFalse("Production SearchContent title processing must run off Main", parsedOnMain.get())
            compose.onNodeWithTag(SHELL_TAG).performClick()
            compose.runOnIdle { assertEquals(1, shellClicks.get()) }
            release.countDown()

            if (deviceClass.isTelevision) {
                waitForCard(entries.first().id)
                compose.onNodeWithTag(TvDiscoveryTestTags.card(entries.first().id))
                    .assert(hasContentDescription("Prepared search movie", substring = true)).performClick()
            } else {
                compose.waitUntil(10_000L) {
                    compose.onAllNodesWithText("Prepared search movie").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Prepared search movie").performClick()
            }
            assertEquals(entries.map(MediaEntry::id), selectedVersions.get())
            assertFalse("Visible Search cards and summary must reuse prepared titles", parsedOnMain.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun refreshKeepsSearchCardsAndVersionsAtomicAndRejectsACancelledAccountBatch() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parsedOnMain = AtomicBoolean(false)
        val selectedVersions = AtomicReference<List<String>>()
        val original = listOf(
            movie("original-first", "EN - Original search movie (2026)"),
            movie("original-second", "FR - Original search movie (2026)"),
        )
        val metadata = heldPresentationMetadata(started, release, parsedOnMain)
        val refresh = listOf(
            movie("original-first", "EN - Replacement search movie (2026)", metadata),
            movie("replacement-second", "FR - Replacement search movie (2026)", metadata),
        )
        val otherAccount = listOf(
            movie("other-account-first", "EN - Other account movie (2026)"),
            movie("other-account-second", "FR - Other account movie (2026)"),
        )
        var state by mutableStateOf(searchState(original))
        try {
            compose.setContent {
                OpenIptvTheme(dynamic = false) {
                    CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                        KeepScreenOnForTest()
                        SearchContent(
                            state = state, onSearchQueryChange = {}, onEntryClick = {},
                            onOpenEditions = { selectedVersions.set(it.map(MediaEntry::id)) },
                        )
                    }
                }
            }
            waitForCard(original.first().id)
            compose.runOnIdle { state = state.copy(searchResults = refresh, searchLoading = true) }
            compose.waitForIdle()
            assertTrue("Search refresh preparation must start", started.await(3, TimeUnit.SECONDS))
            val originalTag = TvDiscoveryTestTags.card(original.first().id)
            compose.onNodeWithTag(originalTag)
                .assert(hasContentDescription("Original search movie", substring = true)).performClick()
            assertEquals("Retained cards must retain their exact version action", original.map(MediaEntry::id), selectedVersions.get())

            compose.runOnIdle { state = searchState(otherAccount).copy(accountBoundaryEpoch = 2) }
            compose.onNodeWithTag(originalTag).assertDoesNotExist()
            release.countDown()
            waitForCard(otherAccount.first().id)
            compose.onNodeWithTag(originalTag).assertDoesNotExist()
            compose.onNodeWithTag(TvDiscoveryTestTags.card(otherAccount.first().id))
                .assert(hasContentDescription("Other account movie", substring = true)).performClick()
            assertEquals(otherAccount.map(MediaEntry::id), selectedVersions.get())
            assertFalse("Refresh title processing must run off Main", parsedOnMain.get())
        } finally {
            release.countDown()
        }
    }

    private fun heldPresentationMetadata(
        started: CountDownLatch,
        release: CountDownLatch,
        parsedOnMain: AtomicBoolean,
    ): Map<String, String> = object : Map<String, String> by emptyMap() {
        override fun get(key: String): String? {
            if (key == "presentation:display_title") {
                val onMain = Looper.myLooper() == Looper.getMainLooper()
                if (onMain) parsedOnMain.set(true)
                started.countDown()
                // The original implementation must fail without blocking its UI thread.
                if (!onMain) check(release.await(10, TimeUnit.SECONDS)) { "Search title preparation was not released" }
            }
            return null
        }
    }

    private fun waitForCard(mediaId: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(mediaId)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun searchState(entries: List<MediaEntry>) = AppUiState(
        route = AppRoute.Search, accountBoundaryEpoch = 1, searchQuery = "movie", searchResults = entries,
        settings = AppSettings(previewMode = PreviewMode.OFF),
    )

    private fun movie(id: String, name: String, metadata: Map<String, String> = emptyMap()) = MediaEntry(
        id = id, providerId = 1L, remoteId = id, type = ContentType.MOVIE, name = name, metadata = metadata,
    )

    private companion object {
        const val SHELL_TAG = "search-responsive-shell"
    }
}
