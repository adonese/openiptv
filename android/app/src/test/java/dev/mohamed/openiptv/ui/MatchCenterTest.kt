package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballMatchDetails
import dev.mohamed.openiptv.domain.FootballMatchEvent
import dev.mohamed.openiptv.domain.FootballMatchEventType
import dev.mohamed.openiptv.domain.FootballMatchPlayer
import dev.mohamed.openiptv.domain.FootballMatchStat
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.FootballMatchTeam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchCenterTest {
    private val now = 1_800_000_000_000L
    private val fixture = FootballFixture(
        id = "f", providerId = 7, league = "England - Premier League", kickoffAt = now - 70 * 60_000L,
        homeTeam = "Liverpool", awayTeam = "Man Utd", broadcaster = "BBC",
        status = FootballMatchStatus.LIVE, statusUpdatedAt = now, homeScore = 1, awayScore = 0, matchClock = "65'",
    )

    private fun details(
        status: FootballMatchStatus = FootballMatchStatus.LIVE,
        events: List<FootballMatchEvent> = emptyList(),
        stats: List<FootballMatchStat> = emptyList(),
        starters: List<FootballMatchPlayer> = emptyList(),
        updatedAt: Long = now,
    ) = FootballMatchDetails(
        fixtureId = "f", status = status, matchClock = "67'", homeScore = 2, awayScore = 0,
        home = FootballMatchTeam("Liverpool", starters = starters), away = FootballMatchTeam("Manchester United"),
        events = events, stats = stats, updatedAt = updatedAt,
    )

    private fun event(type: FootballMatchEventType, player: String, time: String, home: Boolean = true) =
        FootballMatchEvent(type = type, home = home, timeLabel = time, minute = time.substringBefore("'").toInt(), player = player)

    @Test
    fun scorersReadOnceEachWithEveryGoalInOrder() {
        val match = details(
            events = listOf(
                event(FootballMatchEventType.OWN_GOAL, "M. Pacheco", "6'"),
                event(FootballMatchEventType.RED_CARD, "L. Yoro", "8'", home = false),
                event(FootballMatchEventType.GOAL, "D. Szoboszlai", "10'"),
                event(FootballMatchEventType.YELLOW_CARD, "D. Szoboszlai", "30'"),
                event(FootballMatchEventType.PENALTY_GOAL, "D. Szoboszlai", "45'+2"),
                event(FootballMatchEventType.GOAL, "B. Fernandes", "80'", home = false),
            ),
        )
        assertEquals(listOf("M. Pacheco 6' og", "D. Szoboszlai 10', 45'+2 pen"), match.scorerLines(home = true))
        assertEquals(listOf("B. Fernandes 80'"), match.scorerLines(home = false))
    }

    @Test
    fun statisticsFormatByUnitAndSplitTheBarByShare() {
        val possession = FootballMatchStat("possession", "Possession", 63.1, 36.9, unit = "%")
        val xg = FootballMatchStat("expected_goals", "Expected goals (xG)", 2.456, 0.6, decimals = 2)
        val shots = FootballMatchStat("shots", "Shots", 28.0, 10.0)
        val none = FootballMatchStat("red_cards", "Red cards", 0.0, 0.0)
        assertEquals("63%", possession.display(possession.home))
        assertEquals(0.631f, possession.homeShare(), 0.001f)
        assertTrue(xg.display(xg.away) == "0.60" || xg.display(xg.away) == "0,60")
        assertEquals("28", shots.display(shots.home))
        assertEquals(0.5f, none.homeShare(), 0f)
    }

    @Test
    fun sectionsAppearOnlyWithContentStatsFirst() {
        val empty = MatchCenterState(fixture, details = details(status = FootballMatchStatus.SCHEDULED))
        assertEquals(emptyList<MatchCenterSection>(), empty.sections())
        assertEquals(emptyList<MatchCenterSection>(), MatchCenterState(fixture).sections())
        val lineupsOnly = MatchCenterState(fixture, details = details(starters = listOf(FootballMatchPlayer("A. Player"))))
        assertEquals(listOf(MatchCenterSection.Lineups), lineupsOnly.sections())
        val full = MatchCenterState(
            fixture,
            details = details(
                events = listOf(event(FootballMatchEventType.GOAL, "A", "10'")),
                stats = listOf(FootballMatchStat("shots", "Shots", 1.0, 2.0)),
                starters = listOf(FootballMatchPlayer("A. Player")),
            ),
        )
        assertEquals(listOf(MatchCenterSection.Stats, MatchCenterSection.Timeline, MatchCenterSection.Lineups), full.sections())
    }

    @Test
    fun theCentreTakesThePublishersStateAndStopsClaimingLiveWhenItsCopyIsOld() {
        val loading = MatchCenterState(fixture)
        assertEquals(1, loading.homeScore())
        assertEquals("65'", loading.clock())
        assertTrue(loading.isLiveAt(now))

        val loaded = loading.copy(details = details(), loading = false)
        assertEquals(2, loaded.homeScore())
        assertEquals("67'", loaded.clock())
        assertTrue(loaded.isLiveAt(now))
        assertEquals(MATCH_CENTER_LIVE_REFRESH_MS, loaded.refreshIntervalMs())

        val stale = loading.copy(details = details(updatedAt = now - FOOTBALL_SCORE_FRESHNESS_MS - 1))
        assertFalse(stale.isLiveAt(now))

        val finished = loading.copy(details = details(status = FootballMatchStatus.FINISHED))
        assertEquals(FootballMatchStatus.FINISHED, finished.status())
        assertFalse(finished.isLiveAt(now))
        assertEquals(MATCH_CENTER_IDLE_REFRESH_MS, finished.refreshIntervalMs())

        // An unknown publisher state keeps the fixture list's.
        val unknown = loading.copy(details = details(status = FootballMatchStatus.UNKNOWN))
        assertEquals(FootballMatchStatus.LIVE, unknown.status())
    }
}
