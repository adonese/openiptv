package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.printToLog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.core.M3U_DIRECT_PLAYBACK_METADATA
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DetailsScreenUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun televisionRateOpensThumbsInPlaceThatSaveAndReturnToRate() {
        val rating = mutableStateOf<dev.mohamed.openiptv.data.ContentRating?>(null)
        val saving = mutableStateOf(false)
        val writes = mutableListOf<dev.mohamed.openiptv.data.ContentRating?>()
        val entry = MediaEntry("movie:rate", 1L, "rate", ContentType.MOVIE, name = "A title",
            metadata = mapOf(dev.mohamed.openiptv.provider.CatalogServerProviderClient.METADATA_SERVER_ID to "movie:rate"))
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    DetailsContent(entry = entry, programs = emptyList(), series = null,
                        onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                        onPlayEpisode = {}, onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
                        contentRating = rating.value, ratingSaving = saving.value,
                        onContentRating = { writes += it; saving.value = true })
                }
            }
        }
        val rate = SERIES_RATING_ACTION_TAG
        fun thumb(choice: dev.mohamed.openiptv.data.ContentRating) = "content-rating-" + choice.name
        val love = thumb(dev.mohamed.openiptv.data.ContentRating.LOVED_IT)
        val like = thumb(dev.mohamed.openiptv.data.ContentRating.LIKED_IT)
        val notForMe = thumb(dev.mohamed.openiptv.data.ContentRating.NOT_MY_THING)
        fun menuClosed() = compose.onAllNodesWithTag(DETAILS_RATING_MENU_TAG).fetchSemanticsNodes().isEmpty()
        // Rate opens the thumbs where it is, on the current rating or I like this.
        fun openThumbs(expectedEntry: String) {
            compose.onNodeWithTag(rate).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.onNodeWithTag(rate).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
            compose.waitUntilFocused(expectedEntry)
        }
        fun finishSave(saved: dev.mohamed.openiptv.data.ContentRating?, result: String, shot: String) {
            // Idle waits would run the result's timer out; hold the clock to read it.
            compose.mainClock.autoAdvance = false
            compose.runOnIdle { rating.value = saved; saving.value = false }
            compose.mainClock.advanceTimeBy(200L)
            compose.onNodeWithText(result).assertIsDisplayed()
            assertFalse(menuClosed())
            captureDetails(shot)
            compose.mainClock.autoAdvance = true
            // The thumbs close themselves after the result and give focus back to Rate.
            compose.waitUntil(5_000) { menuClosed() }
            compose.waitUntilFocused(rate)
        }

        openThumbs(like)
        compose.onNodeWithText("I like this").assertIsDisplayed()
        captureDetails("thumbs-entry")
        compose.onNodeWithTag(like).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(love)
        captureDetails("thumbs-love-focused")
        compose.onNodeWithTag(love).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(love).assertIsFocused()
        compose.onNodeWithTag(love).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(like).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.waitUntilFocused(notForMe)
        compose.onNodeWithTag(notForMe).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(notForMe).assertIsFocused()
        // Back leaves without a write.
        compose.onNodeWithTag(notForMe).pressRemoteKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.waitUntil(5_000) { menuClosed() }
        compose.waitUntilFocused(rate)
        assertTrue(writes.isEmpty())

        // A save keeps focus on the thumb, ignores a second OK while it runs, then says Saved.
        openThumbs(like)
        compose.onNodeWithTag(like).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(like).assertIsFocused()
        compose.onNodeWithTag(like).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(listOf<dev.mohamed.openiptv.data.ContentRating?>(dev.mohamed.openiptv.data.ContentRating.LIKED_IT), writes)
        finishSave(dev.mohamed.openiptv.data.ContentRating.LIKED_IT, "Saved", "thumbs-saved")

        // The rating is where focus enters next time; OK on it removes it.
        openThumbs(like)
        compose.onNodeWithTag(like).assertIsSelected()
        compose.onNodeWithText("OK removes your rating").assertIsDisplayed()
        captureDetails("thumbs-rated")
        compose.onNodeWithTag(like).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(null, writes.last())
        finishSave(null, "Rating removed", "thumbs-removed")

        // A failed save stays open on the same thumb and says so.
        openThumbs(like)
        compose.onNodeWithTag(like).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(love)
        compose.onNodeWithTag(love).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(dev.mohamed.openiptv.data.ContentRating.LOVED_IT, writes.last())
        compose.runOnIdle { saving.value = false }
        compose.onNodeWithText("Couldn’t save").assertIsDisplayed()
        captureDetails("thumbs-failed")
        compose.onNodeWithTag(love).assertIsFocused()
        assertFalse(menuClosed())
        compose.onNodeWithTag(love).pressRemoteKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.waitUntilFocused(rate)
        assertEquals(3, writes.size)
    }

    @Test
    fun arabicSynopsisKeepsDialogueAndSentencePunctuationInReadingOrder() {
        val plot = "- مرحباً بالعالم.\n- هل نعود إلى المنزل!"
        val entry = MediaEntry(
            id = "movie:arabic", providerId = 1, remoteId = "arabic",
            type = ContentType.MOVIE, name = "Arabic synopsis", plot = plot,
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    DetailsContent(
                        entry = entry, programs = emptyList(), series = null,
                        onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                        onPlayEpisode = {}, onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
                    )
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(DetailsTestTags.HeroSynopsis)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        for (start in listOf(0, plot.indexOf('\n') + 1)) {
            val end = plot.indexOf('\n', start).let { if (it < 0) plot.length else it }
            assertTrue(layout.getBoundingBox(start).left > layout.getBoundingBox(start + 2).left)
            assertTrue(layout.getBoundingBox(end - 1).left < layout.getBoundingBox(start + 2).left)
        }
    }

    @Test
    fun episodeProgressAndFocusKeepRowsTheSameSize() {
        val show = MediaEntry("series:review", 1L, "review", ContentType.SERIES, name = "The Long Way Home",
            plot = "A family reunion brings three generations together on an unfamiliar coast.", year = 2026, genre = "Drama")
        val episodes = listOf("The Arrival", "Crossing", "A Place to Stay", "The Letter", "Homeward").mapIndexed { i, title ->
            Episode("episode:review:$i", 1L, "review", 1, i + 1, title, "https://example.invalid/$i.mp4",
                plot = "An unexpected encounter changes the family's plans for the journey ahead.",
                durationMs = 2_640_000L, resumePositionMs = if (i == 1) 1_056_000L else 0L,
                watchProgress = if (i == 0) WatchProgress("episode:review:0", 2_640_000L, 2_640_000L, true, 1L) else null)
        }
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(960.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                        DetailsContent(entry = show, programs = emptyList(), series = SeriesDetails(show, mapOf(1 to episodes)),
                            onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                            onPlayEpisode = {}, onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
                            requestInitialActionFocus = true)
                    }
                }
            }
        }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        captureDetails("hero")
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(episodes[3].id)))
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(episodes[1].id)))
        val before = compose.onNodeWithText(episodes[1].rowTitle()).fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText(episodes[1].rowTitle()).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitForIdle()
        compose.onNodeWithText(episodes[1].rowTitle()).assertIsFocused()
        val after = compose.onNodeWithText(episodes[1].rowTitle()).fetchSemanticsNode().boundsInRoot
        assertEquals(before.width, after.width, 1f)
        assertEquals(before.height, after.height, 1f)
        compose.onNodeWithTag(DetailsTestTags.episodeTechnicalInfo(episodes[1].id), useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals("26 min left")
        captureDetails("episodes")
    }

    @Test
    fun completingTheFocusedEpisodeRetainsRemoteClickAndItsOptions() {
        val show = MediaEntry("series:focus-completion", 1L, "focus-completion",
            ContentType.SERIES, name = "Focus completion fixture")
        val initial = Episode("episode:focus-completion", 1L, show.remoteId, 1, 1,
            "Focused episode", "https://focus-completion.invalid/selected.mp4", durationMs = 100_000L,
            resumePositionMs = 40_000L,
            watchProgress = WatchProgress("episode:focus-completion", 40_000L, 100_000L, false, 1L))
        val current = mutableStateOf(initial)
        val played = java.util.concurrent.atomic.AtomicReference<Episode>()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(960.dp).height(540.dp)) {
                        DetailsContent(entry = show, programs = emptyList(),
                            series = SeriesDetails(show, mapOf(1 to listOf(current.value))),
                            onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                            onPlayEpisode = played::set, onPlayProgram = {}, onRecordProgram = {},
                            onOpenDetails = {}, requestInitialActionFocus = true)
                    }
                }
            }
        }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(initial.id)))
        val row = compose.onNodeWithTag(DetailsTestTags.EpisodeRow)
        row.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(DetailsTestTags.EpisodeRow)
        assertTrue(row.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnLongClick) != null)
        val before = row.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            current.value = initial.copy(resumePositionMs = 0L,
                watchProgress = initial.watchProgress!!.copy(positionMs = 100_000L, completed = true, playedAt = 2L))
        }
        // Do not request focus again: the watched update must preserve the existing target.
        compose.waitUntilFocused(DetailsTestTags.EpisodeRow)
        row.assertIsDisplayed().assertIsFocused().assert(hasContentDescription("Watched"))
        // Triage D2: a watched episode keeps its options so Mark watched can be reversed in place.
        assertTrue("A watched episode must keep its long-press options",
            row.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnLongClick) != null)
        compose.onNodeWithTag(DetailsTestTags.episodeOptions(initial.id)).assertIsDisplayed()
        val after = row.fetchSemanticsNode().boundsInRoot
        assertEquals(before.top, after.top, 2f)
        assertEquals(before.width, after.width, 1f)
        assertEquals(before.height, after.height, 1f)
        row.pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(initial.id, played.get()?.id)
        assertEquals(initial.streamUrl, played.get()?.streamUrl)
        assertTrue(played.get()?.isWatched() == true)
    }

    private fun captureDetails(name: String) {
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("detailsCapture") != "true") return
        compose.waitForIdle()
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        java.io.File(instrumentation.targetContext.filesDir, "details-$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    @Test
    fun continuationEpisodePlaysWhileTheRemainingSeasonsLoadWithoutStealingFocus() {
        val show = MediaEntry(
            id = "series:partial", providerId = 1, remoteId = "partial",
            type = ContentType.SERIES, name = "Cached Series",
        )
        val current = Episode(
            id = "episode:current", providerId = 1, seriesRemoteId = show.remoteId,
            seasonNumber = 4, episodeNumber = 7, name = "Current episode",
            streamUrl = "https://example.invalid/current.mp4",
            durationMs = 2_000_000L, resumePositionMs = 800_000L, lastPlayedAt = 100L,
        )
        val pilot = current.copy(id = "episode:pilot", seasonNumber = 1, episodeNumber = 1, name = "Pilot", resumePositionMs = 0L, lastPlayedAt = null)
        val next = current.copy(id = "episode:next", episodeNumber = 8, name = "Next episode", resumePositionMs = 0L, lastPlayedAt = null)
        val playedEpisode = java.util.concurrent.atomic.AtomicReference<Episode>()
        val request = DetailsLoadRequest(show.id)
        val state = mutableStateOf(requireNotNull(
            AppUiState(
                route = AppRoute.Details(show.id),
                details = DetailsState(entry = show, seriesLoading = true),
            ).applySeriesDetailsResult(request, SeriesDetails(show, mapOf(4 to listOf(current)))),
        ))
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        DetailsContent(
                            entry = show, programs = emptyList(), series = state.value.details.series,
                            seriesLoading = state.value.details.seriesLoading,
                            onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                            onPlayEpisode = playedEpisode::set, onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
                            requestInitialActionFocus = true,
                        )
                    }
                }
            }
        }

        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assertIsDisplayed().assertIsFocused()
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assert(hasText("Resume S4 E7"))
        assertEquals(current.id, playedEpisode.get()?.id)
        compose.onNodeWithTag(DetailsTestTags.SeriesLoading).assertIsDisplayed()
        compose.onNodeWithText("Updating episodes…").assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(4)).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(DetailsTestTags.seasonOption(4))
        compose.runOnIdle {
            state.value = requireNotNull(state.value.applySeriesDetailsResult(
                request,
                SeriesDetails(show, mapOf(1 to listOf(pilot), 4 to listOf(current, next))),
                completeSnapshot = true,
            ))
        }

        compose.onAllNodesWithTag(DetailsTestTags.SeriesLoading).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.seasonOption(4)).assertIsFocused()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(4)).performClick()
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(next.id)))
        compose.onNodeWithTag(DetailsTestTags.episodeRow(next.id), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).performClick()
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(pilot.id)))
        compose.onNodeWithTag(DetailsTestTags.episodeRow(pilot.id), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun tvMovieNamesItsQualityOnlyWhenItStandsOutAndLeavesTheRestToAbout() {
        val fullHd = MediaEntry(
            id = "movie:artless-badges", providerId = 1L, remoteId = "artless-badges",
            type = ContentType.MOVIE, name = "AR-SUBS - A Film (2026)", genre = "Drama, Family, Mystery",
            rating = 9.5, durationMs = 112 * 60_000L, cast = "Rhea Ames, David Okafor, Lise Varga",
            plot = "A family returns home after many years.\nAn unexpected visitor changes their plans.",
            metadata = declaredMediaTechnicalMetadata(
                width = 1920, height = 1080, fileSizeBytes = 1_000_000_000L, source = "XTREAM_VOD_INFO",
            ),
        )
        val entry = mutableStateOf(fullHd)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        DetailsContent(
                            entry = entry.value, programs = emptyList(), series = null,
                            onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                            onPlayEpisode = {}, onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.HeroTitle).assertTextEquals("A Film")
        // One facts line: year, two genres and the runtime; no rating, no FHD, no subtitle text.
        compose.onNodeWithTag(DetailsTestTags.HeroMetadata).assertTextEquals("2026 · Drama / Family · 1h 52m")
        compose.onAllNodesWithText("★", substring = true).assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.HeroQualityBadge).assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.HeroSubtitleBadge).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.MovieStarring).assertTextEquals("Starring Rhea Ames, David Okafor")
        compose.onNodeWithTag(DetailsTestTags.HeroArtwork).assertIsDisplayed()
        // The About section and Details card are gone from the page.
        compose.onAllNodesWithTag("details-about-section").assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.MetadataCard).assertCountEquals(0)
        val column = compose.onNodeWithTag(DetailsTestTags.MovieInfoColumn).fetchSemanticsNode().boundsInRoot
        val play = compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Play stays inside the 540 dp screen", play.bottom <= with(compose.density) { 540.dp.toPx() })
        assertTrue(play.top >= column.top)

        compose.runOnIdle {
            entry.value = fullHd.copy(metadata = declaredMediaTechnicalMetadata(
                width = 3840, height = 2160, source = "XTREAM_VOD_INFO",
            ))
        }
        compose.onNodeWithTag(DetailsTestTags.HeroQualityBadge).assertIsDisplayed()
            .assert(hasAnyDescendant(hasText("4K")))
    }

    @Test
    fun m3uSeriesEntryOffersItsDirectPlaylistStream() {
        val playClicks = AtomicInteger()
        val directSeries = MediaEntry(
            id = "series:m3u-direct",
            providerId = 1,
            remoteId = "m3u-direct",
            type = ContentType.SERIES,
            name = "Direct M3U Series Entry",
            streamUrl = "https://example.invalid/series/episode.mp4",
            metadata = mapOf(M3U_DIRECT_PLAYBACK_METADATA to "true"),
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    DetailsContent(
                        entry = directSeries,
                        programs = emptyList(),
                        series = null,
                        onPlay = { playClicks.incrementAndGet() },
                        onToggleFavorite = {},
                        onRecordNow = {},
                        onOpenMultiView = {},
                        onPlayEpisode = {},
                        onPlayProgram = {},
                        onRecordProgram = {},
                        onOpenDetails = {},
                    )
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsDisplayed().performClick()
        compose.onAllNodesWithTag(DetailsTestTags.SeriesLoading).assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.SeriesEmpty).assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.SeriesRetry).assertCountEquals(0)
        assertTrue(playClicks.get() == 1)
    }

    @Test
    fun tvSeriesSplitViewShowsCleanTitleBadgesTheEpisodeAndAReadableAbout() {
        val show = MediaEntry(
            id = "series:lost",
            providerId = 1,
            remoteId = "lost",
            type = ContentType.SERIES,
            name = "AR-SUBS - Lost (2004) (US)",
            plot = "Survivors of a plane crash confront an island full of mysteries.",
            backdropUrl = "https://example.invalid/lost-backdrop.jpg",
            observedVideoWidth = 3_840,
            observedVideoHeight = 2_160,
            videoTrackObservedAt = 1L,
            videoTrackVerificationScope = "MEDIA3_EPISODE_SELECTED_TRACK",
        )
        val episode = Episode(
            id = "episode:lost:14",
            providerId = 1,
            seriesRemoteId = "lost",
            seasonNumber = 1,
            episodeNumber = 14,
            name = "4K-MAX - Special",
            streamUrl = "https://example.invalid/lost-14.mkv",
            imageUrl = "https://example.invalid/lost-14.jpg",
            durationMs = 100_000L,
            resumePositionMs = 40_000L,
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        DetailsContent(
                            entry = show,
                            programs = emptyList(),
                            series = SeriesDetails(show, mapOf(1 to listOf(episode))),
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                            requestInitialActionFocus = true,
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.HeroTitle).assertTextEquals("Lost")
        compose.onAllNodesWithText("AR-SUBS - Lost (2004) (US)").assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.HeroSubtitleBadge).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.HeroQualityBadge).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.HeroQualityBadge).assert(hasAnyDescendant(hasText("4K")))
        compose.onNodeWithTag(DetailsTestTags.HeroSynopsis).assertTextEquals(show.plot)
        compose.onNode(hasText("1 min left") and hasAnyAncestor(hasTestTag(DetailsTestTags.SeriesNextEpisode)),
            useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.HeroArtwork).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.EpisodeListTitle).assertTextEquals("Season 1")
        compose.onNodeWithText("1 episode").assertIsDisplayed()
        // One complete season needs no season list.
        compose.onAllNodesWithTag(DetailsTestTags.SeasonSelector).assertCountEquals(0)
        // The series art leads the column; the title follows it.
        val art = compose.onNodeWithTag(DetailsTestTags.HeroArtwork).fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag(DetailsTestTags.HeroTitle).fetchSemanticsNode().boundsInRoot
        assertTrue("The series title follows the art", title.top >= art.bottom)
        // Nothing follows the episodes: versions and the synopsis open from the actions instead.
        compose.onAllNodesWithTag("details-about-section").assertCountEquals(0)
        compose.onAllNodesWithTag(SeriesVersionsTestTags.Title).assertCountEquals(0)

        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(DetailsTestTags.StartOverAction)
        repeat(2) {
            compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        }
        compose.waitUntilFocused(DetailsTestTags.SeriesMoreAction)
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        // More opens on its first action; About this series follows Refresh episodes. The menu
        // is its own window, so keys go to its focused item.
        compose.waitUntilFocused(DetailsTestTags.RefreshEpisodes)
        compose.onNodeWithTag(DetailsTestTags.RefreshEpisodes).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(DetailsTestTags.SeriesAboutAction)
        compose.onNodeWithTag(DetailsTestTags.SeriesAboutAction).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(DetailsTestTags.SeriesAboutText)
        compose.onNodeWithTag(DetailsTestTags.SeriesAboutDialog).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.SeriesAboutText).assert(hasText(show.plot))
        compose.onNodeWithTag(DetailsTestTags.SeriesAboutText)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(DetailsTestTags.SeriesAboutDialog).fetchSemanticsNodes().isEmpty()
        }
        compose.waitUntilFocused(DetailsTestTags.SeriesMoreAction)
    }

    @Test
    fun tvActionNavigationKeepsTheSeriesTitleVisible() {
        val show = MediaEntry(
            id = "series:initial-hero", providerId = 1, remoteId = "initial-hero",
            type = ContentType.SERIES, name = "A Series With A Visible Title",
            plot = "The description remains in the hero while the first action receives focus.",
        )
        val episode = Episode(
            id = "episode:initial-hero:1", providerId = 1, seriesRemoteId = "initial-hero",
            seasonNumber = 1, episodeNumber = 1, name = "Episode 1",
            streamUrl = "https://example.invalid/initial-hero.mp4",
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        DetailsContent(
                            entry = show, programs = emptyList(),
                            series = SeriesDetails(show, mapOf(1 to listOf(episode))),
                            onPlay = {}, onToggleFavorite = {}, onRecordNow = {},
                            onOpenMultiView = {}, onPlayEpisode = {}, onPlayProgram = {},
                            onRecordProgram = {}, onOpenDetails = {},
                            requestInitialActionFocus = true,
                        )
                    }
                }
            }
        }

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag(DetailsTestTags.SeriesContinueAction)
                .fetchSemanticsNodes()
                .any { it.config.getOrNull(SemanticsProperties.Focused) == true }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assertIsFocused()
        fun assertHeroTitleVisible() {
            val title = compose.onNodeWithTag(DetailsTestTags.HeroTitle).assertIsDisplayed()
            assertTrue(
                "Moving focus between visible actions must not scroll the series title above the screen",
                title.fetchSemanticsNode().boundsInRoot.top >= 0f,
            )
        }
        assertHeroTitleVisible()
        // Split view: the secondary actions sit below Resume.
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(DetailsTestTags.FavoriteAction)
        assertHeroTitleVisible()
        compose.onNodeWithTag(DetailsTestTags.FavoriteAction)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        assertHeroTitleVisible()
    }

    @Test
    fun tvSeriesShowsStructuredEpisodeQualityAndCompleteSizeRange() {
        val show = MediaEntry(
            id = "series:structured-technical-info",
            providerId = 1,
            remoteId = "structured-technical-info",
            type = ContentType.SERIES,
            name = "Structured Technical Series",
        )
        val fullHdEpisode = Episode(
            id = "episode:structured:1",
            providerId = 1,
            seriesRemoteId = show.remoteId,
            seasonNumber = 1,
            episodeNumber = 1,
            name = "First episode",
            streamUrl = "https://example.invalid/structured/1.mkv",
            metadata = declaredMediaTechnicalMetadata(
                width = 1_920,
                height = 1_080,
                fileSizeBytes = 1_000_000_000L,
                source = "XTREAM_SERIES_INFO",
            ),
        )
        val fourKEpisode = Episode(
            id = "episode:structured:2",
            providerId = 1,
            seriesRemoteId = show.remoteId,
            seasonNumber = 1,
            episodeNumber = 2,
            name = "Second episode",
            streamUrl = "https://example.invalid/structured/2.mkv",
            metadata = declaredMediaTechnicalMetadata(
                width = 3_840,
                height = 2_160,
                fileSizeBytes = 2_000_000_000L,
                source = "XTREAM_SERIES_INFO",
            ),
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(1400.dp)) {
                        DetailsContent(
                            entry = show,
                            programs = emptyList(),
                            series = SeriesDetails(show, mapOf(1 to listOf(fullHdEpisode, fourKEpisode))),
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.HeroQualityBadge)
            .assert(hasAnyDescendant(hasText("4K")))
        compose.onNodeWithTag(DetailsTestTags.EpisodeList).performScrollToNode(hasText("First episode", substring = true))
        compose.onNodeWithTag(
            DetailsTestTags.episodeTechnicalInfo(fullHdEpisode.id),
            useUnmergedTree = true,
        ).assertIsDisplayed().assertTextEquals("FHD")
        compose.onNodeWithTag(DetailsTestTags.EpisodeList).performScrollToNode(hasText("Second episode", substring = true))
        // The 4K episode matches the header's 4K, so its row repeats nothing.
        compose.onAllNodesWithTag(
            DetailsTestTags.episodeTechnicalInfo(fourKEpisode.id),
            useUnmergedTree = true,
        ).assertCountEquals(0)
    }

    @Test
    fun tvSeriesDoesNotCreateTechnicalBadgesForAnUnknownEpisodeTitle() {
        val show = MediaEntry(
            id = "series:unknown-technical-info",
            providerId = 1,
            remoteId = "unknown-technical-info",
            type = ContentType.SERIES,
            name = "Unknown Technical Series",
        )
        val unknownEpisode = Episode(
            id = "episode:unknown:1",
            providerId = 1,
            seriesRemoteId = show.remoteId,
            seasonNumber = 1,
            episodeNumber = 1,
            name = "8K MAX Provider Edition",
            streamUrl = "https://example.invalid/unknown/1.mkv",
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(1200.dp)) {
                        DetailsContent(
                            entry = show,
                            programs = emptyList(),
                            series = SeriesDetails(show, mapOf(1 to listOf(unknownEpisode))),
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                        )
                    }
                }
            }
        }

        compose.onAllNodesWithTag(DetailsTestTags.HeroQualityBadge).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(unknownEpisode.id)))
        compose.onNodeWithTag(
            DetailsTestTags.episodeRow(unknownEpisode.id),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        compose.onAllNodesWithTag(
            DetailsTestTags.episodeTechnicalInfo(unknownEpisode.id),
            useUnmergedTree = true,
        ).assertCountEquals(0)
    }

    @Test
    fun phoneHeroContainsLongTitleAndMetadataInsideFixedFrame() {
        val movie = MediaEntry(
            id = "movie:long-hero",
            providerId = 1,
            remoteId = "long-hero",
            type = ContentType.MOVIE,
            name = "The Incredibly Long Provider Supplied Movie Title That Should Never Push Details Actions Away From The Hero Frame",
            genre = "Adventure / Science Fiction / Family / International / Extended Provider Metadata",
            year = 2026,
            rating = 8.7,
            durationMs = 7_200_000,
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(320.dp).height(700.dp)) {
                        DetailsContent(
                            entry = movie,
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
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.Hero).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.HeroTitle).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.HeroMetadata).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.ActionsRow).assertIsDisplayed()

        val heroBounds = compose.onNodeWithTag(DetailsTestTags.Hero)
            .fetchSemanticsNode()
            .boundsInRoot
        val titleBounds = compose.onNodeWithTag(DetailsTestTags.HeroTitle)
            .fetchSemanticsNode()
            .boundsInRoot
        val metadataBounds = compose.onNodeWithTag(DetailsTestTags.HeroMetadata)
            .fetchSemanticsNode()
            .boundsInRoot
        val actionsTop = compose.onNodeWithTag(DetailsTestTags.ActionsRow)
            .fetchSemanticsNode()
            .boundsInRoot
            .top

        assertTrue("Details hero title should stay inside the fixed hero", titleBounds.bottom <= heroBounds.bottom)
        assertTrue("Details hero metadata should stay inside the fixed hero", metadataBounds.bottom <= heroBounds.bottom)
        assertTrue("Details actions should remain below the fixed hero", actionsTop >= heroBounds.bottom)
    }

    @Test
    fun phoneHeroGrowsToContainBadgesAtDoubleTextScale() {
        val movie = MediaEntry(
            id = "movie:large-text-hero",
            providerId = 1,
            remoteId = "large-text-hero",
            type = ContentType.MOVIE,
            name = "AR-SUBS - A Long Movie Title That Needs Two Lines (2026)",
            genre = "Adventure / Science Fiction / Family",
            metadata = declaredMediaTechnicalMetadata(
                width = 1920, height = 1080, fileSizeBytes = 1_000_000_000L, source = "XTREAM_VOD_INFO",
            ),
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Phone,
                    LocalDensity provides Density(density.density, fontScale = 2f),
                ) {
                    Box(Modifier.width(320.dp).height(900.dp)) {
                        DetailsContent(
                            entry = movie,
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
                        )
                    }
                }
            }
        }

        val hero = compose.onNodeWithTag(DetailsTestTags.Hero).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertTrue("The phone hero must grow beyond its normal 310dp minimum", hero.height > with(compose.density) { 310.dp.toPx() })
        listOf(
            DetailsTestTags.HeroTitle,
            DetailsTestTags.HeroMetadata,
            DetailsTestTags.HeroQualityBadge,
            DetailsTestTags.HeroSubtitleBadge,
        ).forEach { tag ->
            val bounds = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("$tag must remain inside the expanded hero", bounds.top >= hero.top && bounds.bottom <= hero.bottom)
        }
        val actions = compose.onNodeWithTag(DetailsTestTags.ActionsRow).fetchSemanticsNode().boundsInRoot
        assertTrue("Actions must follow the expanded hero", actions.top >= hero.bottom)
    }

    @Test
    fun phoneLiveActionsScrollInsteadOfOverflowing() {
        val live = MediaEntry(
            id = "live:actions",
            providerId = 1,
            remoteId = "actions",
            type = ContentType.LIVE,
            name = "Action Channel",
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(280.dp).height(700.dp)) {
                        DetailsContent(
                            entry = live,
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
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.ActionsRow).assert(hasScrollAction())
        compose.onNodeWithTag(DetailsTestTags.RecordAction).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.MultiViewAction).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun resumableMovieOffersWorkingStartOverAction() {
        val startOverClicks = AtomicInteger()
        val movie = MediaEntry(
            id = "movie:resume",
            providerId = 1,
            remoteId = "resume",
            type = ContentType.MOVIE,
            name = "Resumable Movie",
            resumePositionMs = 2_535_000L,
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    Box(Modifier.width(320.dp).height(700.dp)) {
                        DetailsContent(
                            entry = movie,
                            programs = emptyList(),
                            series = null,
                            onPlay = {},
                            onPlayFromStart = { startOverClicks.incrementAndGet() },
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.StartOverAction)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        assertTrue(startOverClicks.get() == 1)
    }

    @Test
    fun providerMetadataAndEpisodeRowsStayBounded() {
        val longText = (1..30).joinToString(" ") { index -> "Provider supplied metadata fragment $index" }
        val series = MediaEntry(
            id = "series:long-metadata",
            providerId = 1,
            remoteId = "long-metadata",
            type = ContentType.SERIES,
            name = "Series With Provider Metadata",
            genre = longText,
            cast = longText,
            director = longText,
            releaseDate = longText,
        )
        val episode = Episode(
            id = "episode:long-title",
            providerId = 1,
            seriesRemoteId = "long-metadata",
            seasonNumber = 1,
            episodeNumber = 1,
            name = (1..24).joinToString(" ") { index -> "Very Long Episode Title Segment $index" },
            plot = longText,
            streamUrl = "https://example.invalid/long-title.mp4",
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(320.dp).height(780.dp)) {
                        DetailsContent(
                            entry = series,
                            programs = emptyList(),
                            series = SeriesDetails(series, mapOf(1 to listOf(episode))),
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.ContentList)
            .performScrollToNode(hasTestTag(DetailsTestTags.MetadataCard))
        compose.onNodeWithTag(DetailsTestTags.MetadataCard).assertIsDisplayed()
        val metadataHeight = compose.onNodeWithTag(DetailsTestTags.MetadataCard)
            .fetchSemanticsNode()
            .boundsInRoot
            .height
        val maxMetadataHeight = with(compose.density) { 180.dp.toPx() }
        assertTrue(
            "Details metadata card should stay bounded for provider text; measured $metadataHeight",
            metadataHeight <= maxMetadataHeight,
        )

        compose.onNodeWithTag(DetailsTestTags.ContentList)
            .performScrollToNode(hasTestTag(DetailsTestTags.EpisodeRow))
        compose.onNodeWithTag(DetailsTestTags.EpisodeRow).assertIsDisplayed()
        val episodeRowBounds = compose.onNodeWithTag(DetailsTestTags.EpisodeRow)
            .fetchSemanticsNode()
            .boundsInRoot
        val episodeTitleBounds = compose.onNodeWithTag(DetailsTestTags.EpisodeTitle, useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot

        val maxEpisodeRowHeight = with(compose.density) { 120.dp.toPx() }
        assertTrue(
            "Episode row should stay compact for long provider titles; measured ${episodeRowBounds.height}",
            episodeRowBounds.height <= maxEpisodeRowHeight,
        )
        assertTrue("Episode title should stay inside its row", episodeTitleBounds.bottom <= episodeRowBounds.bottom)
    }

    @Test
    fun liveProgrammesAreComposedLazily() {
        val live = MediaEntry(
            id = "live:lazy-programmes",
            providerId = 1,
            remoteId = "lazy-programmes",
            type = ContentType.LIVE,
            name = "Lazy Programme Channel",
        )
        // Forty half-hour programmes from local midnight: all today, and more than the old cap of 30.
        val today = scheduleDayStart(System.currentTimeMillis())
        val programs = (1..40).map { number ->
            Program(
                id = "program:$number",
                providerId = 1,
                channelId = "lazy-programmes",
                title = "Programme $number",
                startAt = today + (number - 1) * 1_800_000L,
                endAt = today + number * 1_800_000L,
            )
        }

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(1000.dp).height(650.dp)) {
                        DetailsContent(
                            entry = live,
                            programs = programs,
                            series = null,
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                        )
                    }
                }
            }
        }

        // No archive: the section is a plain schedule that opens on today.
        compose.onNodeWithText("Schedule").assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.scheduleDay(today)).assertIsSelected()
        compose.onAllNodesWithText("Programme 40", useUnmergedTree = true).assertCountEquals(0)

        compose.onNodeWithTag(DetailsTestTags.ContentList).performScrollToNode(hasText("Programme 40"))

        compose.onNodeWithText("Programme 40").assertIsDisplayed()
    }

    @Test
    fun seriesEpisodesAreComposedLazily() {
        val series = MediaEntry(
            id = "series:lazy",
            providerId = 1,
            remoteId = "lazy",
            type = ContentType.SERIES,
            name = "Lazy Series",
        )
        val episodes = (1..80).map { number ->
            Episode(
                id = "episode:$number",
                providerId = 1,
                seriesRemoteId = "lazy",
                seasonNumber = 1,
                episodeNumber = number,
                name = "Episode $number",
                streamUrl = "https://example.invalid/$number.mp4",
            )
        }

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                KeepScreenOnForTest()
                DetailsContent(
                    entry = series,
                    programs = emptyList(),
                    series = SeriesDetails(series, mapOf(1 to episodes)),
                    onPlay = {},
                    onToggleFavorite = {},
                    onRecordNow = {},
                    onOpenMultiView = {},
                    onPlayEpisode = {},
                    onPlayProgram = {},
                    onRecordProgram = {},
                    onOpenDetails = {},
                )
            }
        }

        compose.onNodeWithText("Lazy Series").assertIsDisplayed()
        compose.onAllNodesWithText("E80 · Episode 80", useUnmergedTree = true).assertCountEquals(0)

        compose.onNodeWithTag(DetailsTestTags.ContentList).performScrollToNode(hasText("E80 · Episode 80"))

        compose.onNodeWithText("E80 · Episode 80").assertIsDisplayed()
    }

    @Test
    fun seriesDefaultsToCurrentResumeAndOffersFocusedSeasonSelection() {
        val playedEpisode = java.util.concurrent.atomic.AtomicReference<Episode>()
        val series = MediaEntry(
            id = "series:lost",
            providerId = 1,
            remoteId = "lost",
            type = ContentType.SERIES,
            name = "Lost",
        )
        val seasonOne = Episode(
            id = "episode:13",
            providerId = 1,
            seriesRemoteId = "lost",
            seasonNumber = 1,
            episodeNumber = 13,
            name = "Hearts and Minds",
            streamUrl = "https://example.invalid/13.mp4",
            durationMs = 100_000L,
            lastPlayedAt = 100L,
            watchProgress = WatchProgress(
                mediaId = "episode:13",
                positionMs = 100_000L,
                durationMs = 100_000L,
                completed = true,
                playedAt = 100L,
            ),
        )
        val seasonTwoResume = Episode(
            id = "episode:14",
            providerId = 1,
            seriesRemoteId = "lost",
            seasonNumber = 2,
            episodeNumber = 14,
            name = "One of Them",
            streamUrl = "https://example.invalid/14.mp4",
            durationMs = 100_000L,
            resumePositionMs = 40_000L,
            lastPlayedAt = 200L,
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(1000.dp).height(650.dp)) {
                        DetailsContent(
                            entry = series,
                            programs = emptyList(),
                            series = SeriesDetails(
                                series,
                                mapOf(0 to emptyList(), 1 to listOf(seasonOne), 2 to listOf(seasonTwoResume)),
                            ),
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = playedEpisode::set,
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
            .assertIsDisplayed()
            .assert(hasText("Resume S2 E14"))
            .performClick()
        assertTrue(playedEpisode.get()?.id == seasonTwoResume.id)

        compose.onNodeWithTag(DetailsTestTags.SeasonSelector).assertIsDisplayed()
        compose.onAllNodesWithTag(DetailsTestTags.seasonOption(0)).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(seasonTwoResume.id)))
        compose.onNodeWithTag(DetailsTestTags.episodeRow(seasonTwoResume.id), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.episodeTechnicalInfo(seasonTwoResume.id), useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals("1 min left")

        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).performClick().assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(seasonOne.id)))
        compose.onNodeWithTag(DetailsTestTags.episodeRow(seasonOne.id), useUnmergedTree = true)
            .assertIsDisplayed()
        // A watched row carries the ✓ on its still (spoken "Watched") rather than a text label.
        compose.onNode(hasTestTag(DetailsTestTags.EpisodeWatchedBadge) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(seasonOne.id))), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onAllNodesWithTag(DetailsTestTags.episodeRow(seasonTwoResume.id), useUnmergedTree = true)
            .assertCountEquals(0)
    }

    @Test
    fun televisionDpadMovesFromSeriesActionAcrossSeasonsAndIntoEpisodes() {
        val playedEpisode = java.util.concurrent.atomic.AtomicReference<Episode>()
        val series = MediaEntry(
            id = "series:dpad",
            providerId = 1,
            remoteId = "dpad",
            type = ContentType.SERIES,
            name = "D-pad Series",
        )
        val seasonOneResume = Episode(
            id = "episode:dpad:1",
            providerId = 1,
            seriesRemoteId = "dpad",
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Season One",
            streamUrl = "https://example.invalid/dpad/1.mp4",
            durationMs = 100_000L,
            resumePositionMs = 40_000L,
            lastPlayedAt = 200L,
        )
        val seasonTwo = Episode(
            id = "episode:dpad:2",
            providerId = 1,
            seriesRemoteId = "dpad",
            seasonNumber = 2,
            episodeNumber = 1,
            name = "Season Two",
            streamUrl = "https://example.invalid/dpad/2.mp4",
            durationMs = 100_000L,
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) {
                    inputModeManager.requestInputMode(InputMode.Keyboard)
                }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(1000.dp).height(650.dp)) {
                        DetailsContent(
                            entry = series,
                            programs = emptyList(),
                            series = SeriesDetails(
                                series,
                                mapOf(1 to listOf(seasonOneResume), 2 to listOf(seasonTwo)),
                            ),
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = playedEpisode::set,
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                            requestInitialActionFocus = true,
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assertIsFocused()
        // Split view: Right reaches the selected season; Up/Down change it in the season list.
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).assertIsFocused().assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(2))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsFocused().assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).assertIsFocused().assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(2))

        compose.onNodeWithTag(DetailsTestTags.seasonOption(2))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(DetailsTestTags.EpisodeRow)
        compose.onNodeWithTag(DetailsTestTags.EpisodeRow).assertIsFocused().assert(hasText("E1 · Season Two"))
        compose.onNodeWithTag(DetailsTestTags.EpisodeRow)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(2))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsFocused()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assertIsFocused()
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(2))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsFocused()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(DetailsTestTags.EpisodeRow)
        compose.onNodeWithTag(DetailsTestTags.EpisodeRow)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertTrue(playedEpisode.get()?.id == seasonTwo.id)
    }

    @Test
    fun televisionEpisodeLongPressOffersMarkWatchedAction() {
        val markedEpisode = java.util.concurrent.atomic.AtomicReference<Episode>()
        val series = MediaEntry(
            id = "series:long-press",
            providerId = 1,
            remoteId = "long-press",
            type = ContentType.SERIES,
            name = "Long Press Series",
        )
        val episode = Episode(
            id = "episode:long-press:1",
            providerId = 1,
            seriesRemoteId = series.remoteId,
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Pilot",
            streamUrl = "https://example.invalid/long-press/1.mp4",
            durationMs = 100_000L,
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(1_000.dp).height(800.dp)) {
                        DetailsContent(
                            entry = series,
                            programs = emptyList(),
                            series = SeriesDetails(series, mapOf(1 to listOf(episode))),
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onMarkEpisodeWatched = markedEpisode::set,
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.EpisodeList).performScrollToNode(hasText("E1 · Pilot"))
        compose.onNodeWithTag(DetailsTestTags.EpisodeRow).performTouchInput { longClick() }

        compose.onNodeWithTag(DetailsTestTags.episodeActionsMenu(episode.id)).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.episodeMarkWatched(episode.id)).performClick()
        assertEquals(episode.id, markedEpisode.get()?.id)
    }
}
