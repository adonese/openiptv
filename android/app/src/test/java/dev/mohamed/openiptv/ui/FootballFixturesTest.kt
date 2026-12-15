package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.FootballFixtureChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FootballFixturesTest {
    private val linked = FootballFixture(
        id = "premier-ars-che",
        providerId = 42,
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
        ),
    )

    @Test
    fun browseProjectionKeepsEveryFixtureAvailableForSearchDiscovery() {
        val unavailable = linked.copy(
            id = "cup-final",
            league = "FA Cup",
            kickoffAt = linked.kickoffAt + 1L,
            broadcaster = "Fixture publisher",
            channels = emptyList(),
        )

        val projection = footballFixtureBrowseProjection("home:all", listOf(linked, unavailable), linked.kickoffAt - 60_000L)

        val shelf = projection.shelf!!
        assertEquals("Football fixtures", shelf.title)
        assertEquals(listOf("Arsenal vs Chelsea", "Arsenal vs Chelsea"), shelf.items.map(TvBrowseItem::displayTitle))
        assertTrue(shelf.items.first().metadata.contains("Premier League"))
        assertEquals("Sports One", shelf.items.first().supportingText)
        assertEquals(null, shelf.items.last().supportingText)
        assertTrue(shelf.items.first().entry.id.startsWith("fixture:42:"))
        assertEquals(linked, projection.fixtureByItemKey.getValue(shelf.items.first().key))
        assertTrue(projection.fixtureByItemKey.containsValue(unavailable))
        assertEquals(1, footballFixtureBrowseProjection("home:all", listOf(unavailable), linked.kickoffAt - 60_000L).shelf?.items?.size)
    }

    @Test
    fun fixtureStateKeepsCurrentProviderRowsDuringRefreshAndDropsCrossProviderRows() {
        val loaded = FootballFixturesState().finishLoad(42, listOf(linked))

        val refreshing = loaded.beginLoad(42)
        val switched = loaded.beginLoad(7)
        val failed = refreshing.failLoad(42, "Offline")

        assertEquals(listOf(linked), refreshing.items)
        assertTrue(refreshing.loading)
        assertTrue(switched.items.isEmpty())
        assertFalse(failed.loading)
        assertEquals("Offline", failed.error)
        assertEquals(listOf(linked), failed.items)
        assertEquals(42L, failed.loadedProviderId)
        assertNull(FootballFixturesState().error)
    }

    @Test
    fun competitionFiltersComeFromEveryReturnedLeagueAndUseServerIdentity() {
        val fixtures = listOf(
            linked.copy(leagueId = "italy-italian-serie-a", league = "Italy - Italian Serie A"),
            linked.copy(leagueId = "germany-german-bundesliga", league = "Germany - German Bundesliga"),
            linked.copy(leagueId = "spain-spanish-la-liga", league = "Spain - Spanish La Liga"),
            linked.copy(leagueId = "ucl-stage", league = "Europe - UEFA Champions League - League Stage"),
            linked.copy(leagueId = "future-tournament", league = "New Invitational"),
            linked.copy(leagueId = "future-tournament", league = "New Invitational renamed"),
            linked.copy(leagueId = "brazil-serie-a", league = "Brazil - Brazilian Serie A"),
            linked.copy(leagueId = "", league = "Legacy League"),
        )

        val competitions = fixtures.fixtureCompetitions()

        assertEquals(7, competitions.size)
        assertEquals(competitions, fixtures.reversed().fixtureCompetitions())
        assertTrue(competitions.contains(FixtureCompetitionGroup("id:future-tournament", "New Invitational")))
        assertTrue(competitions.contains(FixtureCompetitionGroup("name:legacy league", "Legacy League")))
        assertTrue(competitions.any { it.key == "id:italy-italian-serie-a" })
        assertTrue(competitions.any { it.key == "id:brazil-serie-a" })
    }

    @Test
    fun firstFixturePageLooksBackForRunningMatchesWithoutMovingFuturePages() {
        val anchorAt = 1_800_000_000_000L

        assertEquals(
            anchorAt - FOOTBALL_FIXTURE_LOOKBACK_MS,
            footballFixtureRequestStart(anchorAt, pageIndex = 0),
        )
        assertEquals(anchorAt, footballFixtureRequestStart(anchorAt, pageIndex = 1))
        assertEquals(0L, footballFixtureRequestStart(1_000L, pageIndex = 0))
    }

    @Test
    fun reportedStatusReplacesKickoffAgeAndKeepsExtraTimeVisible() {
        val now = 1_800_000_000_000L
        val playing = linked.copy(
            kickoffAt = now - 79 * 60_000L,
            status = FootballMatchStatus.LIVE, statusUpdatedAt = now,
            homeScore = 1, awayScore = 0, matchClock = "67'",
        )
        assertTrue(playing.isLiveAt(now))
        assertEquals("1 – 0", playing.scoreLabel())
        assertEquals("67'", playing.statusLabel(now))
        assertFalse(playing.copy(status = FootballMatchStatus.FINISHED).isVisibleAt(now))
        assertTrue(playing.copy(kickoffAt = now - 4 * 3_600_000L, status = FootballMatchStatus.EXTRA_TIME).isLiveAt(now))
        assertTrue(playing.copy(status = FootballMatchStatus.HALF_TIME).isLiveAt(now))
        assertTrue(playing.copy(status = FootballMatchStatus.PENALTIES).isLiveAt(now))
        assertFalse(playing.copy(status = FootballMatchStatus.POSTPONED).isVisibleAt(now))
        assertFalse(playing.copy(status = FootballMatchStatus.SUSPENDED).isVisibleAt(now))
    }

    @Test
    fun missingAndStaleStatusNeverPretendAMatchIsLive() {
        val now = linked.kickoffAt + 79 * 60_000L
        assertFalse(linked.isLiveAt(now))
        assertEquals("Awaiting update", linked.statusLabel(now))
        assertNull(linked.scoreLabel())
        val stale = linked.copy(
            status = FootballMatchStatus.LIVE, statusUpdatedAt = now - FOOTBALL_SCORE_FRESHNESS_MS - 1,
            homeScore = 0, awayScore = 0,
        )
        assertFalse(stale.isLiveAt(now))
        assertEquals("Updates delayed", stale.statusLabel(now))
        assertEquals("0 – 0", stale.scoreLabel())
        assertNull(stale.copy(awayScore = null).scoreLabel())
    }

    @Test
    fun at2019PreviewKeeps1900LiveMatchAndDrops1700FinishedMatch() {
        val now = 1_800_000_000_000L
        val finished = linked.copy(id = "1700", kickoffAt = now - 199 * 60_000L,
            status = FootballMatchStatus.FINISHED, statusUpdatedAt = now)
        val live = linked.copy(id = "1900", kickoffAt = now - 79 * 60_000L,
            status = FootballMatchStatus.LIVE, statusUpdatedAt = now, homeScore = 2, awayScore = 1)
        val upcoming = linked.copy(id = "2030", kickoffAt = now + 11 * 60_000L)
        val projection = footballFixtureBrowseProjection("home:all", listOf(finished, upcoming, live), now)
        assertEquals(listOf(live, upcoming), projection.fixtureByItemKey.values.toList())
        assertTrue(projection.shelf!!.items.first().metadata.contains("2 – 1"))
        assertNull(footballFixtureBrowseProjection("home:all", listOf(finished), now).shelf)
    }

    @Test
    fun majorLeagueQuickFiltersLeadWithoutMergingUnrelatedCompetitions() {
        val labels = listOf(
            "Algeria - Ligue 1", "Brazil - Brazilian Serie A", "Egypt - Premier League",
            "England - Premier League", "Spain - Spanish La Liga", "Italy - Italian Serie A",
            "Germany - German Bundesliga", "France - French Ligue 1",
            "Europe - UEFA Champions League - League Stage", "Europe - UEFA Europa League - League Stage",
            "Europe - UEFA Conference League - League Stage", "Another Invitational",
        )
        val fixtures = labels.mapIndexed { index, league -> linked.copy(leagueId = "league-$index", league = league) }
        val competitions = fixtures.reversed().fixtureCompetitions()
        assertEquals((3..10).map { "id:league-$it" }, competitions.take(8).map { it.key })
        assertEquals(12, competitions.size)
        assertEquals(competitions, fixtures.fixtureCompetitions())
        assertEquals(setOf("id:league-0", "id:league-1", "id:league-2", "id:league-11"),
            competitions.drop(8).map { it.key }.toSet())
    }

    @Test
    fun browsePreviewPutsLiveFirstThenUsesKickoffWithoutLeaguePreferences() {
        val now = linked.kickoffAt - 60 * 60_000L
        val liveOtherLeague = linked.copy(
            id = "live-other",
            status = FootballMatchStatus.LIVE, statusUpdatedAt = now,
            league = "Netherlands - Dutch Eredivisie",
            kickoffAt = now - 30 * 60_000L,
        )
        val upcomingOtherLeague = linked.copy(
            id = "upcoming-other",
            league = "Belgium - Belgian Pro League",
            kickoffAt = now + 30 * 60_000L,
        )
        val upcomingPremierLeague = linked.copy(
            id = "upcoming-premier",
            league = "England - Premier League",
            kickoffAt = now + 2 * 60 * 60_000L,
        )

        val projection = footballFixtureBrowseProjection(
            routeKey = "home:all",
            fixtures = listOf(upcomingOtherLeague, upcomingPremierLeague, liveOtherLeague),
            now = now,
        )

        assertEquals(
            listOf(liveOtherLeague, upcomingOtherLeague, upcomingPremierLeague),
            projection.fixtureByItemKey.values.toList(),
        )
    }
}
