package dev.mohamed.openiptv.provider

import android.content.ContextWrapper
import com.sun.net.httpserver.HttpServer
import dev.mohamed.openiptv.domain.FootballMatchEventType
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.FootballScore
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The match centre (`GET /v1/football/fixtures/{id}/match`) as the app reads it. */
class CatalogFootballMatchReadTest {
    @get:Rule val temporary = TemporaryFolder()

    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var server: HttpServer

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            try {
                requests += exchange.requestURI.rawPath
                val body = if (exchange.requestURI.rawPath == "/v1/football/fixtures/fixture%201/match") MATCH else null
                val bytes = (body ?: """{"error":"fixture not found"}""").toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            } finally {
                exchange.close()
            }
        }
        server.start()
    }

    @After
    fun stopServer() = server.stop(0)

    @Test
    fun matchCentreReadsTimelineStatsAndLineups() = runBlocking {
        val match = requireNotNull(client().footballMatch("fixture 1"))
        assertEquals("/v1/football/fixtures/fixture%201/match", requests.first())

        assertEquals("fixture 1", match.fixtureId)
        assertEquals(FootballMatchStatus.LIVE, match.status)
        assertEquals("67'", match.matchClock)
        assertEquals(2, match.homeScore)
        assertEquals(0, match.awayScore)
        assertEquals(FootballScore(1, 0), match.halfTime)
        assertEquals("BBC Sport", match.source)
        assertEquals("Samuel Barrott", match.referee)
        assertNotNull(match.updatedAt)

        assertEquals("Liverpool", match.home.name)
        assertEquals("LIV", match.home.code)
        assertEquals("4-2-3-1", match.home.formation)
        assertEquals("Arne Slot", match.home.manager)
        val captain = match.home.starters.single()
        assertEquals(8, captain.shirtNumber)
        assertTrue(captain.captain)
        assertEquals(2, captain.goals)
        assertEquals(1, captain.yellowCards)
        assertEquals("90'+3", captain.subbedOff)
        assertEquals("90'+3", match.home.substitutes.single().subbedOn)
        assertTrue(match.away.starters.single().redCard)
        assertTrue(match.hasLineups)

        // An unknown event type and a nameless event are left out rather than shown blank.
        assertEquals(
            listOf(FootballMatchEventType.RED_CARD, FootballMatchEventType.PENALTY_GOAL, FootballMatchEventType.SUBSTITUTION),
            match.events.map { it.type },
        )
        val red = match.events.first()
        assertFalse(red.home)
        assertEquals("L. Yoro", red.player)
        val penalty = match.events[1]
        assertEquals(45, penalty.minute)
        assertEquals(2, penalty.addedTime)
        assertEquals("D. Szoboszlai", match.events.last().playerOff)

        assertEquals(listOf("possession", "expected_goals"), match.stats.map { it.key })
        assertEquals(63.1, match.stats[0].home, 0.0)
        assertEquals("%", match.stats[0].unit)
        assertEquals(2, match.stats[1].decimals)
    }

    @Test
    fun aFixtureWithoutAMatchCentreReadsAsNone() = runBlocking {
        assertNull(client().footballMatch("league-only"))
        assertEquals("/v1/football/fixtures/league-only/match", requests.single())
    }

    @Test
    fun aMatchBeforeKickoffHasTeamsAndEmptySections() {
        val match = client().parseFootballMatch(
            org.json.JSONObject(
                """{"fixture_id":"x","status":"SCHEDULED","home_score":null,"away_score":null,
                   "home":{"name":"Leeds United","short_name":"Leeds","starters":[],"substitutes":[]},
                   "away":{"name":"Coventry City","starters":[],"substitutes":[]},
                   "events":[],"stats":[],"source":"BBC Sport","updated_at":"2026-11-28T09:00:00Z"}""",
            ),
            "x",
        )
        assertEquals(FootballMatchStatus.SCHEDULED, match.status)
        assertNull(match.homeScore)
        assertNull(match.halfTime)
        assertEquals("Leeds", match.home.shortName)
        assertFalse(match.hasLineups)
        assertTrue(match.events.isEmpty() && match.stats.isEmpty())
    }

    private fun client() = CatalogServerProviderClient(
        profile = ProviderProfile(
            id = PROFILE_ID,
            name = "Catalog",
            type = ProviderType.CATALOG_SERVER,
            serverUrl = "http://127.0.0.1:${server.address.port}",
        ),
        secrets = ProviderSecrets(accessToken = "read-token"),
        http = HttpClient(CacheContext(temporary.newFolder())),
    )

    private class CacheContext(private val directory: File) : ContextWrapper(null) {
        override fun getCacheDir(): File = directory
    }

    private companion object {
        const val PROFILE_ID = 4L
        const val MATCH = """{
            "fixture_id": "fixture 1", "status": "LIVE", "match_clock": "67'",
            "home_score": 2, "away_score": 0, "half_time": {"home": 1, "away": 0},
            "home": {"name": "Liverpool", "short_name": "Liverpool", "code": "LIV", "formation": "4-2-3-1",
                "manager": "Arne Slot",
                "starters": [{"name": "D. Szoboszlai", "shirt_number": 8, "position": "Midfielder", "captain": true,
                    "goals": 2, "yellow_cards": 1, "subbed_off": "90'+3"}, {"name": ""}],
                "substitutes": [{"name": "J. Gomez", "shirt_number": 2, "subbed_on": "90'+3"}]},
            "away": {"name": "Manchester United", "short_name": "Man Utd",
                "starters": [{"name": "L. Yoro", "shirt_number": 15, "red_card": true}], "substitutes": []},
            "events": [
                {"type": "RED_CARD", "team": "away", "time_label": "8'", "minute": 8, "player": "L. Yoro"},
                {"type": "VAR_CHECK", "team": "home", "time_label": "20'", "minute": 20, "player": "Someone"},
                {"type": "GOAL", "team": "home", "time_label": "30'", "minute": 30, "player": ""},
                {"type": "PENALTY_GOAL", "team": "home", "time_label": "45'+2", "minute": 45, "added_time": 2,
                    "player": "D. Szoboszlai"},
                {"type": "SUBSTITUTION", "team": "home", "time_label": "90'+3", "minute": 90, "added_time": 3,
                    "player": "J. Gomez", "player_off": "D. Szoboszlai"}
            ],
            "stats": [
                {"key": "possession", "label": "Possession", "home": 63.1, "away": 36.9, "unit": "%"},
                {"key": "expected_goals", "label": "Expected goals (xG)", "home": 2.46, "away": 0.63, "decimals": 2},
                {"key": "broken", "label": "Broken", "home": -1, "away": 3}
            ],
            "referee": "Samuel Barrott", "source": "BBC Sport", "updated_at": "2026-11-22T17:45:00Z"
        }"""
    }
}
