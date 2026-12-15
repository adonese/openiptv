package dev.mohamed.openiptv.ui

import android.os.SystemClock
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.RecommendationAction
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContinuationCardUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun continuationCardShowsExactActionEpisodeContextProgressAndTouchMenu() {
        val item = episodeItem()
        val startOverCount = AtomicInteger()
        val markWatchedCount = AtomicInteger()
        val removeCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier) {
                    ContinuationCard(
                        item = item,
                        onPlay = {},
                        onViewDetails = {},
                        onStartOver = { startOverCount.incrementAndGet() },
                        onMarkWatched = { markWatchedCount.incrementAndGet() },
                        onRemove = { removeCount.incrementAndGet() },
                        modifier = Modifier.width(320.dp),
                    )
                }
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ContinuationBadge, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("CONTINUE", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("The Example Show", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("S01 E02 · A New Chapter", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("30 min left", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationCard(item.id)).assertContentDescriptionEquals(
            "CONTINUE The Example Show. S01 E02 · A New Chapter. 30 min left. Pick up where you left off. Long press or choose More options for item actions",
        )
        val actionLabels = compose.onNodeWithTag(HomeTestTags.continuationCard(item.id))
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsActions.CustomActions)
            .orEmpty()
            .map { it.label }
        assertEquals(listOf("View series", "Start over", "Mark watched", "Remove from Continue Watching"), actionLabels)

        compose.onNodeWithTag(HomeTestTags.continuationMore(item.id)).assertIsDisplayed().performClick()
        compose.onNodeWithTag(HomeTestTags.continuationMenu(item.id)).assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationDetails(item.id)).assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationMarkWatched(item.id)).performClick()
        assertEquals(1, markWatchedCount.get())
        assertEquals(0, startOverCount.get())
        assertEquals(0, removeCount.get())
    }

    @Test
    fun longPressOnContinuationCardOpensRemoteFriendlyActionMenu() {
        val item = episodeItem()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                ContinuationCard(
                    item = item,
                    onPlay = {},
                    onViewDetails = {},
                    onStartOver = {},
                    onMarkWatched = {},
                    onRemove = {},
                    modifier = Modifier.width(320.dp),
                )
            }
        }

        compose.onNodeWithTag(HomeTestTags.continuationCard(item.id)).performTouchInput { longClick() }

        compose.onNodeWithTag(HomeTestTags.continuationMenu(item.id)).assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationDetails(item.id)).assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationStartOver(item.id)).assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationMarkWatched(item.id)).assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationRemove(item.id)).assertIsDisplayed()
    }

    @Test
    fun heldTvSelectOpensActionsButRequiresAFreshPressToChooseOne() {
        val item = episodeItem()
        val playCount = AtomicInteger()
        val detailsCount = AtomicInteger()
        val startOverCount = AtomicInteger()
        val markWatchedCount = AtomicInteger()
        val removeCount = AtomicInteger()
        compose.setContent {
            CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                OpenIptvTheme(dynamic = false) {
                    ContinuationCard(
                        item = item,
                        onPlay = { playCount.incrementAndGet() },
                        onViewDetails = { detailsCount.incrementAndGet() },
                        onStartOver = { startOverCount.incrementAndGet() },
                        onMarkWatched = { markWatchedCount.incrementAndGet() },
                        onRemove = { removeCount.incrementAndGet() },
                        modifier = Modifier.width(320.dp),
                    )
                }
            }
        }

        val card = compose.onNodeWithTag(HomeTestTags.continuationCard(item.id))
        card.performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(HomeTestTags.continuationCard(item.id))
        card.assertIsFocused()
        compose.mainClock.autoAdvance = false

        val downTime = SystemClock.uptimeMillis()
        card.performKeyPress(
            KeyEvent(
                NativeKeyEvent(
                    downTime,
                    downTime,
                    NativeKeyEvent.ACTION_DOWN,
                    NativeKeyEvent.KEYCODE_DPAD_CENTER,
                    0,
                ),
            ),
        )
        compose.mainClock.advanceTimeBy(1_000L)
        compose.mainClock.advanceTimeByFrame()

        val menu = compose.onNodeWithTag(HomeTestTags.continuationMenu(item.id))
        menu.assertIsDisplayed()
        menu.performKeyPress(
            KeyEvent(
                NativeKeyEvent(
                    downTime,
                    downTime + 600L,
                    NativeKeyEvent.ACTION_DOWN,
                    NativeKeyEvent.KEYCODE_DPAD_CENTER,
                    2,
                ),
            ),
        )
        menu.performKeyPress(
            KeyEvent(
                NativeKeyEvent(
                    downTime,
                    downTime + 650L,
                    NativeKeyEvent.ACTION_UP,
                    NativeKeyEvent.KEYCODE_DPAD_CENTER,
                    0,
                ),
            ),
        )

        menu.assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationMore(item.id)).assertDoesNotExist()
        assertEquals(0, playCount.get())
        assertEquals(0, detailsCount.get())
        assertEquals(0, startOverCount.get())
        assertEquals(0, markWatchedCount.get())
        assertEquals(0, removeCount.get())

        val freshDownTime = downTime + 1_000L
        menu.performKeyPress(
            KeyEvent(
                NativeKeyEvent(
                    freshDownTime,
                    freshDownTime,
                    NativeKeyEvent.ACTION_DOWN,
                    NativeKeyEvent.KEYCODE_DPAD_CENTER,
                    0,
                ),
            ),
        )
        menu.performKeyPress(
            KeyEvent(
                NativeKeyEvent(
                    freshDownTime,
                    freshDownTime + 50L,
                    NativeKeyEvent.ACTION_UP,
                    NativeKeyEvent.KEYCODE_DPAD_CENTER,
                    0,
                ),
            ),
        )
        compose.mainClock.advanceTimeByFrame()

        compose.onNodeWithTag(HomeTestTags.continuationMenu(item.id)).assertDoesNotExist()
        assertEquals(0, playCount.get())
        assertEquals(1, detailsCount.get())
        assertEquals(0, startOverCount.get())
        assertEquals(0, markWatchedCount.get())
        assertEquals(0, removeCount.get())
    }

    @Test
    fun startSeriesRecommendationRatesItsTitleWithTheSameThumbsAsDetails() {
        val rated = mutableListOf<ContentRating?>()
        val hides = AtomicInteger()
        val item = FeedItem(
            id = "recommendation:series",
            continuationType = FeedContinuationType.START,
            media = MediaEntry(
                id = "7:series:new",
                providerId = 7L,
                remoteId = "new",
                type = ContentType.SERIES,
                name = "Something New",
                metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "7:series:new"),
            ),
            reason = "Because you watched The Example Show",
            canonicalWorkId = "work-new",
            deliveryId = "delivery-new",
            allowedActions = setOf(
                RecommendationAction.DETAILS,
                RecommendationAction.MORE_LIKE_THIS,
                RecommendationAction.NOT_INTERESTED,
                RecommendationAction.ALREADY_WATCHED,
            ),
        )
        val ratings = object : FeedItemRatingController {
            override val state = MutableStateFlow(FeedRatingState())
            override fun load(item: FeedItem) {
                state.value = FeedRatingState(itemId = item.id, target = item.ratingTarget())
            }
            override fun rate(item: FeedItem, rating: ContentRating?) {
                rated += rating
                state.value = state.value.copy(rating = rating)
            }
        }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                ContinuationCard(
                    item = item,
                    onPlay = {},
                    onViewDetails = {},
                    onStartOver = {},
                    onMarkWatched = {},
                    onRemove = {},
                    ratings = ratings,
                    onBeforeHide = { hides.incrementAndGet() },
                    modifier = Modifier.width(240.dp),
                )
            }
        }

        compose.onNodeWithTag(HomeTestTags.continuationMore(item.id)).performClick()

        compose.onNodeWithTag(HomeTestTags.continuationDetails(item.id)).assertIsDisplayed()
        compose.onNodeWithText("Inspired by your viewing history", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(HomeTestTags.continuationStartOver(item.id)).assertDoesNotExist()
        compose.onNodeWithTag(HomeTestTags.continuationMarkWatched(item.id)).assertIsDisplayed()
        // A recommendation has no separate Remove: Not for me takes it off the rows.
        compose.onNodeWithTag(HomeTestTags.continuationRemove(item.id)).assertDoesNotExist()
        compose.onNodeWithText("Rate this show").assertIsDisplayed()
        compose.onNodeWithTag("content-rating-LIKED_IT").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(listOf<ContentRating?>(ContentRating.LIKED_IT), rated)
        // Pressing your rating again removes it.
        compose.onNodeWithTag("content-rating-LIKED_IT").performClick()
        compose.waitForIdle()
        assertEquals(listOf(ContentRating.LIKED_IT, null), rated)
        compose.onNodeWithTag("content-rating-NOT_MY_THING").performClick()
        compose.waitForIdle()
        assertEquals(1, hides.get())
        assertEquals(listOf(ContentRating.LIKED_IT, null, ContentRating.NOT_MY_THING), rated)

        val actionLabels = compose.onNodeWithTag(HomeTestTags.continuationCard(item.id))
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsActions.CustomActions)
            .orEmpty()
            .map { it.label }
        assertEquals(
            listOf("View details", "Mark as already watched", "Not for me", "I like this", "Love this"),
            actionLabels,
        )
    }

    private fun episodeItem(): FeedItem {
        val episode = Episode(
            id = "7:episode:2",
            providerId = 7L,
            seriesRemoteId = "show",
            seasonNumber = 1,
            episodeNumber = 2,
            name = "EN - The Example Show - S01E02 - A New Chapter 1080P",
            streamUrl = "https://stream/episode-2",
            durationMs = 45 * 60_000L,
        )
        return FeedItem(
            id = "continue:show",
            continuationType = FeedContinuationType.CONTINUE,
            media = MediaEntry(
                id = episode.id,
                providerId = 7L,
                remoteId = "2",
                type = ContentType.EPISODE,
                name = episode.name,
                logoUrl = "https://images.invalid/episode.jpg",
                durationMs = episode.durationMs,
                resumePositionMs = 15 * 60_000L,
            ),
            episode = episode,
            parentSeries = MediaEntry(
                id = "7:series:show",
                providerId = 7L,
                remoteId = "show",
                type = ContentType.SERIES,
                name = "The Example Show",
            ),
            progress = WatchProgress(
                mediaId = episode.id,
                positionMs = 15 * 60_000L,
                durationMs = 45 * 60_000L,
                completed = false,
                playedAt = 100L,
            ),
            reason = "Pick up where you left off",
            episodeQueue = listOf(episode),
        )
    }
}
