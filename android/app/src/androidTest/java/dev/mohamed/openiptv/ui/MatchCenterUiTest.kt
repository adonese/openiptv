package dev.mohamed.openiptv.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballFixtureChannel
import dev.mohamed.openiptv.domain.FootballMatchDetails
import dev.mohamed.openiptv.domain.FootballMatchEvent
import dev.mohamed.openiptv.domain.FootballMatchEventType
import dev.mohamed.openiptv.domain.FootballMatchPlayer
import dev.mohamed.openiptv.domain.FootballMatchStat
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.FootballMatchTeam
import dev.mohamed.openiptv.domain.FootballScore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MatchCenterUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val now = 1_800_000_000_000L
    private val channel = FootballFixtureChannel(remoteId = "100", localMediaId = "42:live:100", name = "NM: beIN SP⚽RTS 1 ᴴᴰ")
    private val second = FootballFixtureChannel(remoteId = "101", localMediaId = "42:live:101", name = "Event Feed")
    private val fixture = FootballFixture(
        id = "match", providerId = 42, league = "England - Premier League", kickoffAt = now - 70 * 60_000L,
        homeTeam = "Liverpool", awayTeam = "Manchester United", broadcaster = "BBC",
        status = FootballMatchStatus.LIVE, statusUpdatedAt = now, homeScore = 2, awayScore = 0,
        matchClock = "67'", channels = listOf(channel, second),
    )
    private val details = FootballMatchDetails(
        fixtureId = "match", status = FootballMatchStatus.LIVE, matchClock = "67'", homeScore = 2, awayScore = 0,
        halfTime = FootballScore(1, 0),
        home = FootballMatchTeam(
            "Liverpool", shortName = "Liverpool", formation = "4-2-3-1", manager = "Arne Slot",
            starters = listOf(FootballMatchPlayer("D. Szoboszlai", shirtNumber = 8, captain = true, goals = 2)),
        ),
        away = FootballMatchTeam(
            "Manchester United", shortName = "Man Utd", formation = "3-4-3",
            starters = listOf(FootballMatchPlayer("L. Yoro", shirtNumber = 15, redCard = true)),
        ),
        events = listOf(
            FootballMatchEvent(FootballMatchEventType.RED_CARD, home = false, timeLabel = "8'", minute = 8, player = "L. Yoro"),
            FootballMatchEvent(FootballMatchEventType.GOAL, home = true, timeLabel = "10'", minute = 10, player = "D. Szoboszlai"),
            FootballMatchEvent(FootballMatchEventType.PENALTY_GOAL, home = true, timeLabel = "52'", minute = 52, player = "D. Szoboszlai"),
        ),
        stats = listOf(
            FootballMatchStat("possession", "Possession", 63.1, 36.9, unit = "%"),
            FootballMatchStat("shots", "Shots", 18.0, 4.0),
        ),
        referee = "Samuel Barrott",
        source = "BBC Sport",
        updatedAt = now,
    )

    @Test
    fun liveMatchShowsScoreScorersStatsAndWatchesOnTheBestChannel() {
        var watched: FootballFixtureChannel? = null
        var searched = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MatchCenterScreen(
                    center = MatchCenterState(fixture, details = details, loading = false),
                    onWatch = { watched = it },
                    onFindChannels = { searched = true },
                    onRetry = {},
                    onClose = {},
                    nowMillis = { now },
                )
            }
        }

        compose.onNodeWithTag(MatchCenterTestTags.Scoreboard)
            .assert(hasContentDescription("Liverpool 2, Manchester United 0"))
            .assertIsDisplayed()
        compose.onNodeWithText("D. Szoboszlai 10', 52' pen", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Half-time 1–0", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("LIVE · 67'").assertIsDisplayed()

        // Stats lead; each row names both values.
        compose.onNodeWithTag(MatchCenterTestTags.stat("possession"))
            .assert(hasContentDescription("Possession: 63% to 37%"))
        compose.onNodeWithTag(MatchCenterTestTags.Attribution).assertExists()

        compose.onNodeWithTag(MatchCenterTestTags.section(MatchCenterSection.Timeline)).performClick()
        compose.onNodeWithTag(MatchCenterTestTags.Screen).assertExists()
        compose.onNodeWithText("Kick-off", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag(MatchCenterTestTags.stat("possession")).assertDoesNotExist()

        compose.onNodeWithTag(MatchCenterTestTags.section(MatchCenterSection.Lineups)).performClick()
        compose.onNodeWithText("Manager: Arne Slot", useUnmergedTree = true).assertExists()

        compose.onNodeWithTag(MatchCenterTestTags.Watch).assertIsDisplayed().performClick()
        assertEquals(channel, watched)
        compose.onNodeWithText("Watch on beIN SPORTS 1", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(MatchCenterTestTags.channel(second.localMediaId)).performClick()
        assertEquals(second, watched)
        compose.onNodeWithTag(MatchCenterTestTags.FindChannels).performClick()
        assertTrue(searched)
    }

    @Test
    fun beforeKickoffItSaysWhenLineupsArriveAndFindsChannelsWhenNoneAreListed() {
        val upcoming = fixture.copy(
            status = FootballMatchStatus.SCHEDULED, homeScore = null, awayScore = null, matchClock = "",
            kickoffAt = now + 90 * 60_000L, channels = emptyList(),
        )
        var searched = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MatchCenterScreen(
                    center = MatchCenterState(
                        upcoming,
                        details = details.copy(
                            status = FootballMatchStatus.SCHEDULED, homeScore = null, awayScore = null, halfTime = null,
                            events = emptyList(), stats = emptyList(),
                            home = details.home.copy(starters = emptyList()), away = details.away.copy(starters = emptyList()),
                        ),
                        loading = false,
                    ),
                    onWatch = {},
                    onFindChannels = { searched = true },
                    onRetry = {},
                    onClose = {},
                    nowMillis = { now },
                )
            }
        }
        compose.onNodeWithTag(MatchCenterTestTags.Message).assertIsDisplayed()
        compose.onNodeWithText("Line-ups usually appear about an hour before kickoff, and stats once the match starts.", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithTag(MatchCenterTestTags.Watch).assertDoesNotExist()
        compose.onNodeWithTag(MatchCenterTestTags.FindChannels).performClick()
        assertTrue(searched)
    }

    @Test
    fun aFailedFirstReadOffersRetryAndAMissingCentreSaysSo() {
        var retried = false
        var center by mutableStateOf(
            MatchCenterState(fixture, loading = false, error = "Match details are unavailable"),
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MatchCenterScreen(
                    center = center,
                    onWatch = {},
                    onFindChannels = {},
                    onRetry = { retried = true },
                    onClose = {},
                    nowMillis = { now },
                )
            }
        }
        compose.onNodeWithTag(MatchCenterTestTags.Retry).performClick()
        assertTrue(retried)
        compose.runOnIdle { center = MatchCenterState(fixture, loading = false, unavailable = true) }
        compose.onNodeWithText("Stats, timeline and line-ups aren't available for this match.", useUnmergedTree = true)
            .assertIsDisplayed()
        // The match stays watchable without its centre.
        compose.onNodeWithTag(MatchCenterTestTags.Watch).assertIsDisplayed()
    }
}
