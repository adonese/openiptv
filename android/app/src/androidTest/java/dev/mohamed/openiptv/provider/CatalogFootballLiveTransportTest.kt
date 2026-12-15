package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogFootballLiveTransportTest {
    @Test
    fun refreshReadsScoreChangesAndPreservesNullableScores() = runBlocking {
        var fields = """"status":"HALF_TIME","home_score":0,"away_score":2,"match_clock":"HT",
            "status_updated_at":"2026-10-25T16:19:00Z""""
        val access = FixtureAccess { body(fields) }
        val client = client(access)
        val first = client.footballFixtures(1, Long.MAX_VALUE).single()
        assertEquals(FootballMatchStatus.HALF_TIME, first.status)
        assertEquals(0, first.homeScore)
        assertEquals(2, first.awayScore)
        assertEquals("HT", first.matchClock)
        assertTrue(first.statusUpdatedAt!! > first.kickoffAt)
        fields = """"status":"FINISHED","home_score":1,"away_score":2,"match_clock":"FT""""
        val final = client.footballFixtures(1, Long.MAX_VALUE).single()
        assertEquals(FootballMatchStatus.FINISHED, final.status)
        assertEquals(1, final.homeScore)
        assertEquals(first.id, final.id)
        fields = """"status":"FUTURE_STATUS","home_score":null,"away_score":"not-a-score""""
        val unknown = client.footballFixtures(1, Long.MAX_VALUE).single()
        assertEquals(FootballMatchStatus.UNKNOWN, unknown.status)
        assertNull(unknown.homeScore)
        assertNull(unknown.awayScore)
        assertNull(unknown.statusUpdatedAt)
        assertEquals(3, access.reads)
    }

    @Test
    fun accountChangeRejectsAnOutstandingScoreRefresh() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val access = FixtureAccess { release.await(); body("\"status\":\"LIVE\"") }
        val client = client(access)
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { client.footballFixtures(1, Long.MAX_VALUE) }.exceptionOrNull()
        }
        access.active = "another-account"
        release.complete(Unit)
        assertTrue(pending.await() is StaleAccountGenerationException)
    }

    private fun client(access: FixtureAccess) = CatalogServerProviderClient(
        profile = ProviderProfile(id = 42, ownerNamespace = ACCOUNT, name = "Fixtures", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test"),
        secrets = ProviderSecrets(), http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        accountCatalogAccess = access,
    )

    private class FixtureAccess(val response: suspend () -> String) : AccountCatalogAccess {
        var active = ACCOUNT
        var reads = 0
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == "https://catalog.example.test"
        override fun activeNamespace(catalogBaseUrl: String) = active
        override fun isActive(namespace: String) = active == namespace
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            reads++
            return AccountCatalogResponse(ACCOUNT, response())
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse =
            error("Score refresh must not mutate account state")
    }

    private fun body(fields: String) = """{"items":[{"id":"fixture", "league":"Premier League",
        "kickoff_at":"2026-10-25T15:00:00Z","home_team":"Home","away_team":"Away",$fields}]}"""

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
