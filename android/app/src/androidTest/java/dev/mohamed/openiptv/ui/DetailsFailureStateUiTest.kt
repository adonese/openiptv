package dev.mohamed.openiptv.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DetailsFailureStateUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun seriesFailureExplainsTheProblemAndOffersRetry() {
        val retryCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    DetailsContent(
                        entry = series(),
                        programs = emptyList(),
                        series = null,
                        onPlay = {},
                        onToggleFavorite = {},
                        onRecordNow = {},
                        onOpenMultiView = {},
                        onPlayEpisode = {},
                        onPlayProgram = {},
                        onRecordProgram = {},
                        onOpenDetails = {},
                        seriesError = "The episode service is temporarily unavailable.",
                        onRetrySeries = { retryCount.incrementAndGet() },
                    )
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.SeriesError).assertIsDisplayed()
        compose.onNodeWithText("Episodes unavailable").assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.SeriesRetry).performClick()
        assertEquals(1, retryCount.get())
    }

    private fun series(): MediaEntry =
        MediaEntry(
            id = "1:series:show",
            providerId = 1L,
            remoteId = "show",
            type = ContentType.SERIES,
            name = "Show",
        )
}
