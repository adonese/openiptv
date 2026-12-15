package dev.mohamed.openiptv.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.FootballFixtureChannel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FootballFixturesUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun fixturePreviewKeepsCardDiscoveryAndViewAllAsSeparateActions() {
        val fixture = FootballFixture(
            id = "fixture-one",
            providerId = 42,
            league = "Premier League",
            kickoffAt = 1_787_493_600_000L,
            homeTeam = "Arsenal",
            awayTeam = "Chelsea",
            broadcaster = "Fixture publisher",
            channels = listOf(
                FootballFixtureChannel(
                    serverMediaId = "1:live:100",
                    remoteId = "100",
                    localMediaId = "42:live:100",
                    name = "Sports One",
                    matchSource = "EXPLICIT",
                ),
            ),
        )
        var clicked: FootballFixture? = null
        var viewedAll = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                FootballFixturesRow(
                    fixtures = listOf(fixture),
                    onFixtureClick = { clicked = it },
                    onViewAll = { viewedAll = true },
                    nowMillis = { fixture.kickoffAt - 60_000L },
                )
            }
        }

        compose.onNodeWithText("Football fixtures").assertIsDisplayed()
        compose.onNodeWithText("Arsenal vs Chelsea").assertIsDisplayed()
        compose.onNodeWithText("Sports One").assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.card(fixture.id)).performClick()
        assertEquals(fixture, clicked)
        compose.onNodeWithText("View all").performClick()
        assertEquals(true, viewedAll)
    }

    @Test
    fun fixtureWithoutALinkedChannelRemainsSelectableForDiscovery() {
        val fixture = FootballFixture(
            id = "fixture-unavailable",
            providerId = 42,
            league = "Premier League",
            kickoffAt = 1_787_493_600_000L,
            homeTeam = "Arsenal",
            awayTeam = "Chelsea",
            broadcaster = "BBC One",
        )
        var clicked: FootballFixture? = null
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                FootballFixturesRow(
                    fixtures = listOf(fixture),
                    onFixtureClick = { clicked = it },
                    onViewAll = {},
                    nowMillis = { fixture.kickoffAt - 60_000L },
                )
            }
        }

        // The card does not narrate the search it performs; it stays selectable.
        compose.onAllNodesWithText("Search available channels").assertCountEquals(0)
        compose.onNodeWithTag(FootballFixturesTestTags.card(fixture.id)).assertIsDisplayed().performClick()
        assertEquals(fixture, clicked)
    }

    @Test
    fun sportsPageFiltersLeaguesAndOpensTheMatchCentreFromEachMatch() {
        val linked = FootballFixture(
            id = "linked",
            providerId = 42,
            leagueId = "premier-league",
            league = "Premier League",
            kickoffAt = 1_787_493_600_000L,
            homeTeam = "Arsenal",
            awayTeam = "Chelsea",
            broadcaster = "Fixture publisher",
            channels = listOf(
                FootballFixtureChannel(
                    remoteId = "100",
                    localMediaId = "42:live:100",
                    name = "Sports One",
                    matchSource = "EXPLICIT",
                ),
                FootballFixtureChannel(
                    remoteId = "101",
                    localMediaId = "42:live:101",
                    name = "Event Feed",
                    matchSource = "EXPLICIT",
                ),
            ),
        )
        val cup = linked.copy(
            id = "cup",
            leagueId = "new-invitational",
            league = "Zeta Invitational",
            kickoffAt = linked.kickoffAt + 3_600_000L,
            homeTeam = "Liverpool",
            awayTeam = "Everton",
            channels = emptyList(),
        )
        var selectedFixture: FootballFixture? = null
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                FootballFixturesScreen(
                    state = FootballFixturesState(
                        items = listOf(cup, linked),
                        loadedProviderId = 42,
                        windowStartAt = 1_787_400_000_000L,
                        windowEndAt = 1_788_004_800_000L,
                    ),
                    onPreviousWindow = {},
                    onNextWindow = {},
                    onRetry = {},
                    onFixtureClick = { selectedFixture = it },
                    nowMillis = { linked.kickoffAt - 60_000L },
                )
            }
        }

        compose.onNodeWithTag(FootballFixturesTestTags.AllMatchesFilter).assertIsSelected()
        compose.onNodeWithTag(FootballFixturesTestTags.List)
            .performScrollToNode(hasTestTag(FootballFixturesTestTags.card(linked.id)))
        // One action per match: it opens the match centre, which lists the channels to watch it on.
        compose.onNodeWithTag(FootballFixturesTestTags.card(linked.id))
            .assert(hasText("Arsenal"))
            .assert(hasText("Chelsea"))
            .assert(hasText("2 channels", substring = true))
            .assertIsDisplayed()
            .performClick()
        assertEquals(linked, selectedFixture)
        compose.onAllNodesWithText("Sports One").assertCountEquals(0)
        compose.onNodeWithTag(FootballFixturesTestTags.List)
            .performScrollToNode(hasTestTag(FootballFixturesTestTags.card(cup.id)))
        compose.onNodeWithTag(FootballFixturesTestTags.card(cup.id)).assertIsDisplayed()
        compose.onNodeWithTag(
            FootballFixturesTestTags.competitionFilter("id:new-invitational"),
        ).performClick()
        compose.onNodeWithTag(FootballFixturesTestTags.card(linked.id)).assertDoesNotExist()
        compose.onNodeWithTag(FootballFixturesTestTags.card(cup.id)).assertIsDisplayed()
        compose.onNodeWithTag(
            FootballFixturesTestTags.competitionFilter("id:premier-league"),
        ).performClick()
        compose.onNodeWithTag(FootballFixturesTestTags.card(cup.id)).assertDoesNotExist()
        compose.onNodeWithTag(FootballFixturesTestTags.card(linked.id)).assertIsDisplayed()
    }

    @Test
    fun sportsPageKeepsARecentlyStartedMatchInTheLiveSection() {
        val now = 1_800_000_000_000L
        val running = FootballFixture(
            id = "running",
            status = FootballMatchStatus.LIVE, statusUpdatedAt = now,
            providerId = 42,
            league = "USA - Major League Soccer",
            kickoffAt = now - 60 * 60_000L,
            homeTeam = "San Diego",
            awayTeam = "LA Galaxy",
            broadcaster = "Fixture publisher",
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                FootballFixturesScreen(
                    state = FootballFixturesState(
                        items = listOf(running),
                        loadedProviderId = 42,
                        anchorAt = now,
                        windowStartAt = now,
                        windowEndAt = now + FOOTBALL_FIXTURE_WINDOW_MS,
                    ),
                    onPreviousWindow = {},
                    onNextWindow = {},
                    onRetry = {},
                    onFixtureClick = {},
                    nowMillis = { now },
                )
            }
        }

        compose.onNodeWithTag(FootballFixturesTestTags.LiveSection).assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.card(running.id)).assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.card(running.id))
            .assert(hasText("San Diego"))
            .assert(hasText("LA Galaxy"))
    }

    @Test
    fun changingFixtureWindowResetsTheListToItsFirstChronologicalItem() {
        val firstWindowStart = 1_787_400_000_000L
        val firstWindow = (0 until 20).map { index ->
            FootballFixture(
                id = "first-$index",
                providerId = 42,
                leagueId = "league",
                league = "Test League",
                kickoffAt = firstWindowStart + index * 3_600_000L,
                homeTeam = "First Home $index",
                awayTeam = "First Away $index",
                broadcaster = "Fixture publisher",
            )
        }
        val secondWindowStart = firstWindowStart + 7 * 24 * 3_600_000L
        val secondWindow = (0 until 20).map { index ->
            firstWindow[index].copy(
                id = "second-$index",
                kickoffAt = secondWindowStart + index * 3_600_000L,
                homeTeam = "Second Home $index",
                awayTeam = "Second Away $index",
            )
        }
        var state by mutableStateOf(
            FootballFixturesState(
                items = firstWindow,
                loadedProviderId = 42,
                anchorAt = firstWindowStart,
                windowStartAt = firstWindowStart,
                windowEndAt = secondWindowStart,
            ),
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                FootballFixturesScreen(
                    state = state,
                    onPreviousWindow = {},
                    onNextWindow = {},
                    onRetry = {},
                    onFixtureClick = {},
                    nowMillis = { firstWindowStart - 60_000L },
                )
            }
        }

        compose.onNodeWithTag(FootballFixturesTestTags.List)
            .performScrollToNode(hasTestTag(FootballFixturesTestTags.card("first-19")))
        compose.onNodeWithTag(FootballFixturesTestTags.card("first-19")).assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.NextWindow).assertDoesNotExist()
        compose.runOnIdle {
            state = state.copy(
                items = secondWindow,
                pageIndex = 1,
                windowStartAt = secondWindowStart,
                windowEndAt = secondWindowStart + 7 * 24 * 3_600_000L,
            )
        }

        // The new week opens at its controls and first match.
        compose.onNodeWithTag(FootballFixturesTestTags.NextWindow).assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.card("second-0")).assertIsDisplayed()
    }
    @Test
    fun liveScoreMovesToResultsOnFullTimeAndUpcomingStaysChronological() {
        val now = 1_800_000_000_000L
        val live = FootballFixture(
            id = "live-score", providerId = 42, leagueId = "premier", league = "England - Premier League",
            kickoffAt = now - 79 * 60_000L, homeTeam = "Arsenal", awayTeam = "Chelsea", broadcaster = "BBC",
            status = FootballMatchStatus.LIVE, statusUpdatedAt = now,
            homeScore = 2, awayScore = 1, matchClock = "67'",
        )
        val finished = live.copy(id = "old-score", kickoffAt = now - 199 * 60_000L,
            homeTeam = "Old Home", status = FootballMatchStatus.FINISHED)
        val next = live.copy(id = "next-game", leagueId = "zeta", league = "Zeta League",
            kickoffAt = now + 11 * 60_000L, homeTeam = "Next Home", status = FootballMatchStatus.SCHEDULED,
            homeScore = null, awayScore = null)
        val later = next.copy(id = "later-game", leagueId = "alpha", league = "Alpha League",
            kickoffAt = now + 60 * 60_000L, homeTeam = "Later Home")
        var fixtures by mutableStateOf(listOf(later, finished, next, live))
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                FootballFixturesScreen(
                    state = FootballFixturesState(items = fixtures, loadedProviderId = 42, anchorAt = now),
                    onPreviousWindow = {}, onNextWindow = {}, onRetry = {},
                    onFixtureClick = {}, nowMillis = { now },
                )
            }
        }
        compose.onNodeWithTag(FootballFixturesTestTags.competitionFilter("id:premier")).assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.LiveSection).assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.card(live.id))
            .assert(hasText("2 – 1"))
            .assert(hasText("67'", substring = true))
            .assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.card(finished.id)).assertDoesNotExist()
        compose.runOnIdle { fixtures = listOf(later, finished, next, live.copy(status = FootballMatchStatus.FINISHED)) }
        compose.onNodeWithTag(FootballFixturesTestTags.List).performScrollToIndex(0)
        compose.onNodeWithTag(FootballFixturesTestTags.card(next.id)).assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.LiveSection).assertDoesNotExist()
        compose.onNodeWithTag(FootballFixturesTestTags.ResultsFilter).performClick()
        compose.onNodeWithTag(FootballFixturesTestTags.card(live.id))
            .assert(hasText("2 – 1"))
            .assert(hasText("Full-time"))
            .assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.card(next.id)).assertDoesNotExist()
    }

    @Test
    fun staleScoreStopsClaimingLiveWithoutLosingItsLastKnownScore() {
        var now = 1_800_000_000_000L
        val fixture = FootballFixture(id = "stale", providerId = 42, league = "Premier League",
            kickoffAt = now - 79 * 60_000L, homeTeam = "Home", awayTeam = "Away", broadcaster = "BBC",
            status = FootballMatchStatus.HALF_TIME, statusUpdatedAt = now, homeScore = 0, awayScore = 0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                FootballFixturesScreen(
                    state = FootballFixturesState(items = listOf(fixture), loadedProviderId = 42),
                    onPreviousWindow = {}, onNextWindow = {}, onRetry = {}, onFixtureClick = {}, nowMillis = { now },
                )
            }
        }
        compose.onNodeWithTag(FootballFixturesTestTags.LiveSection).assertIsDisplayed()
        compose.runOnIdle { now += FOOTBALL_SCORE_FRESHNESS_MS + 1 }
        compose.mainClock.advanceTimeBy(30_100L)
        compose.onNodeWithTag(FootballFixturesTestTags.LiveSection).assertDoesNotExist()
        compose.onNodeWithTag(FootballFixturesTestTags.AwaitingSection).assertIsDisplayed()
        compose.onNodeWithText("Updates delayed").assertIsDisplayed()
        compose.onNodeWithTag(FootballFixturesTestTags.card(fixture.id)).assert(hasText("0 – 0"))
    }

    @Test
    fun previewUpdatesWithTheClockAndDoesNotRetainExpiredLiveBadges() {
        var now = 1_800_000_000_000L
        val fixture = FootballFixture(id = "preview-live", providerId = 42, league = "Premier League",
            kickoffAt = now - 79 * 60_000L, homeTeam = "Home", awayTeam = "Away", broadcaster = "BBC",
            status = FootballMatchStatus.LIVE, statusUpdatedAt = now, homeScore = 1, awayScore = 0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                FootballFixturesRow(listOf(fixture), onFixtureClick = {}, onViewAll = {}, nowMillis = { now })
            }
        }
        compose.onNodeWithTag(FootballFixturesTestTags.card(fixture.id)).assertIsDisplayed()
        compose.runOnIdle { now += FOOTBALL_SCORE_FRESHNESS_MS + 1 }
        compose.mainClock.advanceTimeBy(30_100L)
        compose.onNodeWithTag(FootballFixturesTestTags.Row).assertDoesNotExist()
    }

}
