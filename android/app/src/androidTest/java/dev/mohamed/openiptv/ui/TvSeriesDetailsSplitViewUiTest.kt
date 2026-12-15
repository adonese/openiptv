package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeExternalMetadataKeys
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The TV series split view: focus model, ranges, fallbacks, title rule, large text and RTL. */
@RunWith(AndroidJUnit4::class)
class TvSeriesDetailsSplitViewUiTest {
    @get:Rule val compose = createComposeRule()

    private val played = CopyOnWriteArrayList<String>()
    private val startedOver = CopyOnWriteArrayList<String>()
    private val leftDetails = AtomicInteger()

    @Test
    fun opensOnResumeThenWalksActionsSeasonListAndOptionsAndBackTwiceLeaves() {
        show(mapOf(1 to (1..8).map { keeper(1, it) }, 2 to (1..4).map { keeper(2, it) }))
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assert(hasText("Resume S1 E4"))
        // The next episode is named once, under Resume, with its time left rather than a percentage.
        assertNextEpisodeLine("The Fourth Tide", "35 min left")
        compose.onNodeWithTag(DetailsTestTags.HeroSynopsis).assertTextEquals(KEEPERS.plot)
        compose.onNodeWithTag(DetailsTestTags.HeroArtwork).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.episodeTechnicalInfo(keeperId(1, 4)), useUnmergedTree = true)
            .assertTextEquals("35 min left")
        compose.onNodeWithTag(DetailsTestTags.episodeTechnicalInfo(keeperId(1, 5)), useUnmergedTree = true)
            .assertTextEquals("51 min")
        compose.onAllNodes(hasText("Resume", substring = true) and hasAnyAncestor(hasTestTag(DetailsTestTags.EpisodeList)),
            useUnmergedTree = true).assertCountEquals(0)
        captureUiUxScreen("series-split-open")

        // Down reaches Start over, Favorite and More, each named by the line under them; Up
        // returns to Resume, which needs no caption.
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("")
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.StartOverAction)
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("Start over")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.FavoriteAction)
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("Add to My list")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.SeriesMoreAction)
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("More options")
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("")

        // Right: the selected season, then the list at the next-up episode rather than E1.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).assertIsSelected()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(1, 4))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertRowFocused(keeperId(1, 5))
        // The start column keeps describing the series and its next episode, not the focused row.
        compose.waitForIdle()
        assertNextEpisodeLine("The Fourth Tide", "35 min left")
        compose.onNodeWithTag(DetailsTestTags.HeroSynopsis).assertTextEquals(KEEPERS.plot)
        captureUiUxScreen("series-split-row-focused")
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertRowFocused(keeperId(1, 4))

        // Right reaches the row's options, inside its card; Left steps back row → season → the
        // last action.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(keeperId(1, 4)))
        val card = compose.onNode(rowMatcher(keeperId(1, 4))).fetchSemanticsNode().boundsInRoot
        val options = compose.onNodeWithTag(DetailsTestTags.episodeOptions(keeperId(1, 4))).fetchSemanticsNode().boundsInRoot
        assertTrue("The ⋮ sits inside its episode card: $options in $card",
            options.left >= card.left && options.right <= card.right && options.top >= card.top && options.bottom <= card.bottom)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertRowFocused(keeperId(1, 4))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)

        // OK on a row plays it in one press.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(1, 4))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertRowFocused(keeperId(1, 5))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) { played.isNotEmpty() }
        assertEquals(listOf(keeperId(1, 5)), played.toList())

        // Back from the list returns to Resume first; a second Back leaves Details.
        compose.dispatchAndroidBack()
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        assertEquals(0, leftDetails.get())
        // Back from the seasons does the same.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        compose.dispatchAndroidBack()
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        assertEquals(0, leftDetails.get())
        compose.dispatchAndroidBack()
        compose.waitUntil(5_000) { leftDetails.get() == 1 }

        // Start over plays the next-up episode from its beginning.
        compose.onNodeWithTag(DetailsTestTags.StartOverAction)
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.onNodeWithTag(DetailsTestTags.StartOverAction).pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(listOf(keeperId(1, 4)), startedOver.toList())
    }

    @Test
    fun longSeasonsOfferRangesAndUpDownSwitchSeasonOrRangeWithTheList() {
        val longSeason = (1..90).map { number -> keeper(1, number, watched = number <= 40, resumable = false) }
        show(mapOf(1 to longSeason, 2 to (1..5).map { keeper(2, it, watched = false, resumable = false) }))
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assert(hasText("Play S1 E41"))

        // Right lands on the selected range of the selected season, then its next-up episode.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonRange(1, 1))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.seasonRange(1, 1)).assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.EpisodeListTitle).assertTextEquals("Season 1 · 31–60")
        captureUiUxScreen("series-split-ranges")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(1, 41))

        // Fast-forward and rewind page through the episodes.
        press(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        compose.waitUntil(5_000) { focusedRowNumber() > 42 }
        val paged = focusedRowNumber()
        press(KeyEvent.KEYCODE_MEDIA_REWIND)
        compose.waitUntil(5_000) { focusedRowNumber() in 31 until paged }

        // Up/Down in the season list switch the range and the list in place.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.seasonRange(1, 1))
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.waitUntilFocused(DetailsTestTags.seasonRange(1, 0))
        compose.onNodeWithTag(DetailsTestTags.seasonRange(1, 0)).assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.EpisodeListTitle).assertTextEquals("Season 1 · 1–30")
        compose.onAllNodesWithTag(DetailsTestTags.episodeRow(keeperId(1, 41)), useUnmergedTree = true).assertCountEquals(0)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.seasonRange(1, 2))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(1, 61))

        // The next season collapses the long season's ranges and opens at its own next-up.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.seasonRange(1, 2))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(2))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).assertIsNotSelected()
        compose.onAllNodesWithTag(DetailsTestTags.seasonRange(1, 0)).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.EpisodeListTitle).assertTextEquals("Season 2")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(2, 1))
        assertTrue(played.isEmpty())
    }

    @Test
    fun returningFromThePlayerRestoresTheEpisodeItsRangeAndItsScroll() {
        val journey = BrowseJourneyState()
        val playing = mutableStateOf(false)
        val routeKey = "details:${KEEPERS.id}"
        val seasons = mapOf(1 to (1..90).map { keeper(1, it, watched = it <= 10, resumable = false) })
        compose.setContent {
            Fixture {
                val holder = rememberSaveableStateHolder()
                CompositionLocalProvider(LocalBrowseJourneyState provides journey, LocalBrowseJourneyRouteKey provides routeKey) {
                    if (!playing.value) {
                        holder.SaveableStateProvider(routeKey) {
                            Details(KEEPERS, seasons, onPlay = { episode ->
                                played += episode.id
                                journey.requestFocusRestore(routeKey)
                                playing.value = true
                            })
                        }
                    } else {
                        val player = remember { FocusRequester() }
                        LaunchedEffect(Unit) { player.requestFocus() }
                        BackHandler { playing.value = false }
                        Box(Modifier.fillMaxSize().focusRequester(player).focusable().testTag("fixture-player")) {
                            Text("Player")
                        }
                    }
                }
            }
        }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonRange(1, 0))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.seasonRange(1, 2))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(1, 61))
        repeat(9) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        assertRowFocused(keeperId(1, 70))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntilFocused("fixture-player")
        assertEquals(listOf(keeperId(1, 70)), played.toList())

        compose.dispatchAndroidBack()
        assertRowFocused(keeperId(1, 70))
        compose.onNodeWithTag(DetailsTestTags.seasonRange(1, 2)).assertIsSelected()
        compose.onNodeWithTag(DetailsTestTags.EpisodeListTitle).assertTextEquals("Season 1 · 61–90")
        // Left from the restored row returns to its range, not to the series' next-up range.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.seasonRange(1, 2))
    }

    @Test
    fun missingStillAndDescriptionShowTheEpisodeNumberAndACompactRow() {
        val withText = keeper(1, 1, watched = false, resumable = false).copy(
            plot = "Footage from the night of the wreck is finally restored, and it shows two boats where there " +
                "should be one, so the harbour board reopens the inquiry.",
        )
        val bare = keeper(1, 2, watched = false, resumable = false).copy(name = "S01E02", plot = "",
            imageUrl = KEEPERS.logoUrl)
        show(mapOf(1 to listOf(withText, bare)))
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        val inBare = hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(bare.id)))
        // The cached poster stand-in is not a still: the backdrop fallback names the episode.
        compose.onNode(hasTestTag(DetailsTestTags.EpisodeStillFallback) and inBare, useUnmergedTree = true)
            .assertIsDisplayed()
        // The title beside the still names the episode; nothing is printed on the still.
        compose.onAllNodes(hasText("E2") and inBare, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodes(hasTestTag(DetailsTestTags.EpisodeDescription) and inBare, useUnmergedTree = true)
            .assertCountEquals(0)
        compose.onNode(rowMatcher(bare.id, "Episode 2")).assertIsDisplayed()
        val describedHeight = compose.onNode(rowMatcher(withText.id, "E1 · The First Tide")).fetchSemanticsNode().boundsInRoot.height
        val compactHeight = compose.onNode(rowMatcher(bare.id, "Episode 2")).fetchSemanticsNode().boundsInRoot.height
        assertTrue("A row without a description is compact: $compactHeight vs $describedHeight", compactHeight < describedHeight)
        val description = textLayout(hasTestTag(DetailsTestTags.EpisodeDescription) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(withText.id))))
        assertTrue(description.lineCount in 2..3)

        // One short season needs no season list: Right goes straight to the next episode.
        compose.onAllNodesWithTag(DetailsTestTags.SeasonSelector).assertCountEquals(0)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(withText.id, "E1 · The First Tide")
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertRowFocused(bare.id, "Episode 2")
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        captureUiUxScreen("series-split-missing-data")
    }

    @Test
    fun codeOnlyTitlesUseTheExternalTitleAndEnglishFallbackIsTaggedForArabicSeries() {
        val episodes = listOf(
            arabic(31, "رسالة بلا عنوان", plot = "تصل إلى سلمى رسالة قديمة بلا اسم مرسل.", language = "ar-SA"),
            arabic(32, "S01E32", plot = "تنقطع الكهرباء عن الحي في ليلة عاصفة.", language = "ar-SA",
                externalTitle = "ليلة العاصفة"),
            arabic(33, "الحلقة 33", plot = "The harbour master returns early from the capital.", language = "en-US"),
            arabic(34, "Episode 34", plot = "", language = null),
        )
        show(mapOf(1 to episodes), entry = HARBOUR)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNode(rowMatcher(episodes[0].id, "E31 · رسالة بلا عنوان")).assertIsDisplayed()
        compose.onNode(rowMatcher(episodes[1].id, "E32 · ليلة العاصفة")).assertIsDisplayed()
        compose.onNode(rowMatcher(episodes[2].id, "E33 · الحلقة 33")).assertIsDisplayed()
        compose.onNode(rowMatcher(episodes[3].id, "Episode 34")).assertIsDisplayed()

        fun tags(id: String) = compose.onAllNodes(hasTestTag(DetailsTestTags.EpisodeLanguageTag) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(id))), useUnmergedTree = true)
        tags(episodes[2].id).assertCountEquals(1)
        tags(episodes[0].id).assertCountEquals(0)
        tags(episodes[1].id).assertCountEquals(0)

        // Titles and descriptions take their direction from the content; facts stay LTR.
        val title = textLayout(hasTestTag(DetailsTestTags.EpisodeTitle) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(episodes[1].id))))
        assertEquals(ResolvedTextDirection.Rtl, title.getParagraphDirection(0))
        val english = textLayout(hasTestTag(DetailsTestTags.EpisodeDescription) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(episodes[2].id))))
        assertEquals(ResolvedTextDirection.Ltr, english.getParagraphDirection(0))
        val facts = textLayout(hasTestTag(DetailsTestTags.episodeTechnicalInfo(episodes[1].id)))
        assertEquals(ResolvedTextDirection.Ltr, facts.getParagraphDirection(0))
        val arabicDescription = textLayout(hasTestTag(DetailsTestTags.EpisodeDescription) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(episodes[0].id))))
        assertEquals(ResolvedTextDirection.Rtl, arabicDescription.getParagraphDirection(0))
        // Arabic text in the viewer column reads RTL but starts at the layout's (left) edge, as
        // every other line does, rather than leaving a ragged edge between title and facts.
        assertRightToLeftFromTheLeftEdge(DetailsTestTags.HeroTitle)
        captureUiUxScreen("series-split-arabic")
    }

    @Test
    fun oneAndAHalfTimesTextShrinksTheViewerAndKeepsOneDescriptionLine() {
        show(mapOf(1 to (1..6).map { keeper(1, it) }), fontScale = 1.5f)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        val art = compose.onNodeWithTag(DetailsTestTags.HeroArtwork).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val expectedWidth = with(compose.density) { 280.dp.toPx() }
        assertEquals("The art narrows to 280 dp", expectedWidth, art.width, 2f)
        val description = textLayout(hasTestTag(DetailsTestTags.EpisodeDescription) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(keeperId(1, 4)))))
        assertEquals(1, description.lineCount)
        // The title takes a second line rather than truncating in the narrow column.
        val title = textLayout(hasTestTag(DetailsTestTags.HeroTitle))
        assertEquals(2, title.lineCount)
        assertTrue("The series title must be complete", !title.isLineEllipsized(1))
        // Labelled actions keep their labels and wrap onto another line; More stays a glyph.
        compose.onNode(hasTestTag(DetailsTestTags.StartOverAction) and hasText("Start over")).assertExists()
        compose.onNode(hasTestTag(DetailsTestTags.FavoriteAction) and hasText(MY_LIST_LABEL)).assertExists()
        compose.onNode(hasTestTag(DetailsTestTags.SeriesMoreAction) and hasContentDescription("More options")).assertExists()
        captureUiUxScreen("series-split-large-text-1_5")
        // The taller column scrolls: a focused action comes fully into view, named by the caption,
        // and Resume brings the art and title back.
        val titleTop = compose.onNodeWithTag(DetailsTestTags.HeroTitle).fetchSemanticsNode().positionInRoot.y
        compose.onNodeWithTag(DetailsTestTags.FavoriteAction).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(DetailsTestTags.FavoriteAction)
        compose.waitForIdle()
        val favorite = compose.onNodeWithTag(DetailsTestTags.FavoriteAction).fetchSemanticsNode()
        assertEquals(favorite.layoutInfo.height.toFloat(), favorite.boundsInRoot.height, 1f)
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("Add to My list")
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.waitForIdle()
        assertEquals(titleTop, compose.onNodeWithTag(DetailsTestTags.HeroTitle).fetchSemanticsNode().positionInRoot.y, 2f)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(1, 4))
    }

    @Test
    fun oneSeventyFiveTimesTextHidesTheViewerAndRowDescriptionsButKeepsNavigation() =
        assertExtraLargeText(1.75f)

    @Test
    fun doubleTextHidesTheViewerAndRowDescriptionsButKeepsNavigation() = assertExtraLargeText(2f)

    private fun assertExtraLargeText(scale: Float) {
        show(mapOf(1 to (1..6).map { keeper(1, it) }), fontScale = scale)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onAllNodesWithTag(DetailsTestTags.HeroArtwork).assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.EpisodeDescription, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.HeroTitle).assertIsDisplayed()
        captureUiUxScreen("series-split-large-text-$scale".replace('.', '_'))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(1, 4))
        val row = compose.onNode(rowMatcher(keeperId(1, 4))).fetchSemanticsNode()
        assertTrue("The focused row stays a full target", row.boundsInRoot.height >= with(compose.density) { 48.dp.toPx() })
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) { played.isNotEmpty() }
        assertEquals(listOf(keeperId(1, 4)), played.toList())
    }

    @Test
    fun rightToLeftMirrorsTheGridAndTheEndDirectionStillLeadsInward() {
        show(mapOf(1 to (1..6).map { keeper(1, it) }, 2 to (1..3).map { keeper(2, it) }), layoutDirection = LayoutDirection.Rtl)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        val info = compose.onNodeWithTag(DetailsTestTags.SeriesInfoColumn).fetchSemanticsNode().boundsInRoot
        val seasons = compose.onNodeWithTag(DetailsTestTags.SeasonSelector).fetchSemanticsNode().boundsInRoot
        val list = compose.onNodeWithTag(DetailsTestTags.EpisodeList).fetchSemanticsNode().boundsInRoot
        assertTrue("The viewer column sits on the right", info.left > seasons.right)
        assertTrue("Episodes sit on the left", list.right <= seasons.left + 1f)
        // Under the mirrored grid, English text keeps its own direction and facts keep their order,
        // while every line starts at the layout's (right) edge.
        val synopsis = textLayout(hasTestTag(DetailsTestTags.HeroSynopsis))
        assertEquals(ResolvedTextDirection.Ltr, synopsis.getParagraphDirection(0))
        assertTrue("The synopsis must align to the right edge", synopsis.getLineRight(0) >= synopsis.size.width - 2f)
        assertEquals(ResolvedTextDirection.Ltr,
            textLayout(hasTestTag(DetailsTestTags.HeroMetadata)).getParagraphDirection(0))
        assertEquals(ResolvedTextDirection.Ltr,
            textLayout(hasTestTag(DetailsTestTags.EpisodeListTitle)).getParagraphDirection(0))
        captureUiUxScreen("series-split-rtl")

        // Under RTL, Left is the end direction: actions → season → list → options.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertRowFocused(keeperId(1, 4))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(keeperId(1, 4)))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(keeperId(1, 4))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
    }

    private fun assertNextEpisodeLine(title: String, time: String) {
        val inLine = hasAnyAncestor(hasTestTag(DetailsTestTags.SeriesNextEpisode))
        compose.onNode(hasText(title) and inLine, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasText(time) and inLine, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun assertRightToLeftFromTheLeftEdge(tag: String) {
        val layout = textLayout(hasTestTag(tag))
        assertEquals(ResolvedTextDirection.Rtl, layout.getParagraphDirection(0))
        assertTrue("$tag must align to the layout's left edge", layout.getLineLeft(0) <= 2f)
    }

    private fun focusedRowNumber(): Int {
        val node = compose.onAllNodes(hasTestTag(DetailsTestTags.EpisodeRow)).fetchSemanticsNodes()
            .firstOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true } ?: return -1
        val text = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ")
        return Regex("E(\\d+) ·").find(text)?.groupValues?.get(1)?.toInt() ?: -1
    }

    private fun rowMatcher(id: String, title: String = rowTitleOf(id)): SemanticsMatcher =
        hasTestTag(DetailsTestTags.EpisodeRow) and hasText(title)

    private fun rowTitleOf(id: String): String {
        val (season, number) = id.split('-').takeLast(2).map(String::toInt)
        return "E$number · ${keeperTitle(season, number)}"
    }

    private fun assertRowFocused(id: String, title: String = rowTitleOf(id)) {
        compose.waitUntilFocused(rowMatcher(id, title))
        compose.onNode(rowMatcher(id, title)).assertIsFocused().assertIsDisplayed()
    }

    private fun textLayout(matcher: SemanticsMatcher): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(matcher, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private fun press(keyCode: Int) = compose.onRoot().pressRemoteKey(keyCode, compose)

    private fun show(
        seasons: Map<Int, List<Episode>>,
        entry: MediaEntry = KEEPERS,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        compose.setContent {
            Fixture(fontScale, layoutDirection) {
                // Registered first, so Details' own Back handling takes priority while enabled.
                BackHandler { leftDetails.incrementAndGet() }
                Details(entry, seasons)
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun Fixture(
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        OpenIptvTheme(darkTheme = true, dynamic = false) {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(
                LocalAppDeviceClass provides AppDeviceClass.Television,
                LocalDensity provides Density(2f, fontScale),
                LocalLayoutDirection provides layoutDirection,
            ) {
                KeepScreenOnForTest()
                Surface(Modifier.width(960.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize()) { content() }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun Details(entry: MediaEntry, seasons: Map<Int, List<Episode>>, onPlay: (Episode) -> Unit = { played += it.id }) {
        DetailsContent(
            entry = entry, programs = emptyList(), series = SeriesDetails(entry, seasons),
            onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
            onPlayEpisode = onPlay, onPlayEpisodeFromStart = { startedOver += it.id },
            onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
            requestInitialActionFocus = true,
        )
    }

    private companion object {
        val KEEPERS = MediaEntry("1:series:keepers", 1L, "keepers", ContentType.SERIES,
            name = "The Saltglass Keepers", year = 2019, genre = "Drama, Mystery",
            plot = "Three generations keep a lighthouse on a storm-bound island.",
            logoUrl = "https://example.invalid/keepers-poster.jpg")
        val HARBOUR = MediaEntry("1:series:harbour", 1L, "harbour", ContentType.SERIES,
            name = "ظلال الميناء القديم", year = 2018, genre = "Drama")
        private val ordinals = listOf("First", "Second", "Third", "Fourth", "Fifth", "Sixth", "Seventh", "Eighth")

        fun keeperId(season: Int, number: Int) = "1:episode:keepers-$season-$number"

        fun keeperTitle(season: Int, number: Int): String =
            if (season == 1 && number <= ordinals.size) "The ${ordinals[number - 1]} Tide" else "Tide $season.$number"

        /** Season 1 by default: E1–E3 watched, E4 partly watched (the next-up), the rest new. */
        fun keeper(season: Int, number: Int, watched: Boolean = season == 1 && number <= 3,
            resumable: Boolean = season == 1 && number == 4): Episode {
            val id = keeperId(season, number)
            val duration = 3_060_000L
            return Episode(id, 1L, "keepers", season, number, keeperTitle(season, number),
                "https://example.invalid/keepers/$season/$number.mp4",
                plot = "With the causeway open for only two hours, Ines crosses to the old signal house and " +
                    "finds the logbook pages someone tried to burn, while the council votes on the light.",
                durationMs = duration,
                resumePositionMs = if (resumable) 950_000L else 0L,
                lastPlayedAt = if (resumable) 100_000L else if (watched) number.toLong() else null,
                watchProgress = when {
                    watched -> WatchProgress(id, duration, duration, true, number.toLong())
                    resumable -> WatchProgress(id, 950_000L, duration, false, 100_000L)
                    else -> null
                },
                metadata = mapOf(EpisodeExternalMetadataKeys.AIR_DATE to "2021-03-${(number % 28 + 1).toString().padStart(2, '0')}"))
        }

        fun arabic(number: Int, name: String, plot: String, language: String?, externalTitle: String? = null): Episode =
            Episode("1:episode:harbour-1-$number", 1L, "harbour", 1, number, name,
                "https://example.invalid/harbour/$number.mp4", plot = plot, durationMs = 2_460_000L,
                metadata = buildMap {
                    language?.let { put(EpisodeExternalMetadataKeys.PLOT_LANGUAGE, it) }
                    externalTitle?.let { put(EpisodeExternalMetadataKeys.TITLE, it) }
                })
    }
}
