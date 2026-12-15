package dev.mohamed.openiptv.provider

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionSummaryTest {
    private val now = java.time.Instant.parse("2026-11-05T12:00:00Z").toEpochMilli()

    /** The client parses expires_at with its own API 23-compatible parser before summarising. */
    private fun summary(json: String): String {
        val account = JSONObject(json)
        val expiresAt = account.optString("expires_at").takeIf(String::isNotBlank)
            ?.let { java.time.Instant.parse(it).toEpochMilli() }
        return account.subscriptionSummary(expiresAt, now)
    }

    @Test
    fun usableSubscriptionNamesItsExpiryDate() {
        val text = summary("""{"status":"Active","usable":true,"expires_at":"2027-06-21T15:34:14Z","max_connections":1}""")

        assertTrue(text, text.startsWith("Subscription active until ") && text.endsWith("2027"))
        assertEquals("Subscription active", summary("""{"authenticated":true,"status":"Active"}"""))
    }

    @Test
    fun unusableSubscriptionSaysWhy() {
        assertEquals("Subscription expired", summary("""{"authenticated":true,"status":"Expired"}"""))
        // The date decides even when the provider still says Active.
        assertEquals(
            "Subscription expired",
            summary("""{"authenticated":true,"status":"Active","expires_at":"2026-11-01T00:00:00Z"}"""),
        )
        assertEquals("Subscription not authorized", summary("""{"authenticated":false,"status":""}"""))
        assertEquals("Subscription banned", summary("""{"authenticated":true,"status":"Banned"}"""))
        assertEquals("Subscription unavailable", summary("""{"usable":false,"status":"Active"}"""))
    }
}
