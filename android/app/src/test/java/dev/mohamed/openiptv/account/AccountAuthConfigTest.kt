package dev.mohamed.openiptv.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountAuthConfigTest {
    @Test
    fun derivesOnlyExpectedKeycloakAndAccountEndpoints() {
        val config = testAuthConfig()

        assertEquals(
            "https://identity.example.test/realms/openiptv/protocol/openid-connect/auth/device",
            config.deviceAuthorizationEndpoint,
        )
        assertEquals(
            "https://identity.example.test/realms/openiptv/protocol/openid-connect/certs",
            config.jwksEndpoint,
        )
        assertEquals(
            "https://account.example.test/account/v1/bootstrap",
            config.accountBootstrapEndpoint,
        )
    }

    @Test
    fun rejectsNonHttpsOrAmbiguousServiceConfiguration() {
        val valid = testAuthConfig()

        listOf(
            "http://identity.example.test/realms/openiptv",
            "https://user@identity.example.test/realms/openiptv",
            "https://identity.example.test/realms/openiptv/",
            "https://identity.example.test/realms/openiptv?other=true",
            "https://identity.example.test/realms/../other",
        ).forEach { issuer ->
            assertThrows(IllegalArgumentException::class.java) { valid.copy(issuer = issuer) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            valid.copy(accountBaseUrl = "http://account.example.test/account")
        }
        assertThrows(IllegalArgumentException::class.java) {
            valid.copy(mobileRedirectUri = "http://oauth.example.test/callback")
        }
        assertThrows(IllegalArgumentException::class.java) {
            valid.copy(tvClientId = valid.mobileClientId)
        }
    }

    @Test
    fun callbackTargetMustMatchExactlyWhileQueryIsAllowed() {
        val config = testAuthConfig()

        assertTrue(config.acceptsMobileCallback("openiptv-community://oauth/callback?code=x&state=y"))
        assertFalse(config.acceptsMobileCallback("openiptv-community://other/callback?code=x"))
        assertFalse(config.acceptsMobileCallback("openiptv-community://oauth/other?code=x"))
        assertFalse(config.acceptsMobileCallback("openiptv-community://oauth/callback?code=x#fragment"))
    }

    @Test
    fun bearerBoundaryAllowsOnlyExactFirstPartyAccountAndCatalogRoutes() {
        val config = testAuthConfig()

        assertTrue(config.acceptsCatalogBase("https://account.example.test"))
        assertTrue(config.acceptsBearerTarget("https://account.example.test/account/v1/bootstrap"))
        assertTrue(config.acceptsBearerTarget("https://account.example.test/v1/me/recommendations?limit=30"))
        assertTrue(config.acceptsBearerTarget("https://account.example.test/v1/me/continue-watching"))
        listOf(
            "status", "catalog", "categories", "media", "media/1%3Amovie%3A2", "media/1/episodes", "football/fixtures", "sports/events",
            "live/directory", "live/channels", "live/channels/lc_0123456789abcdef",
        )
            .forEach { path -> assertTrue(path, config.acceptsCatalogApiTarget("https://account.example.test/v1/$path")) }

        listOf(
            "https://account.example.test/v1/feed",
            "https://account.example.test/v1/live",
            "https://account.example.test/v1/live/other",
            "https://account.example.test/v1/progress/item",
            "https://account.example.test/v1/providers",
            "https://account.example.test/v1/media-export",
            "https://account.example.test/v1/video-observations/item",
            "https://account.example.test/v1/media/../providers",
            "https://account.example.test/v1/media/%2fadmin",
            "https://account.example.test.evil.invalid/v1/me/recommendations",
            "https://evil.invalid/account/v1/bootstrap",
            "https://user@account.example.test/v1/me/recommendations",
            "https://account.example.test:444/v1/me/recommendations",
            "https://account.example.test/v1/me/../feed",
            "https://account.example.test/v1/me/%2e%2e/feed",
            "https://account.example.test/v1/me/recommendations#fragment",
            "http://account.example.test/v1/me/recommendations",
        ).forEach { target -> assertFalse(target, config.acceptsBearerTarget(target)) }
    }

    @Test
    fun catalogReadAllowlistKeepsConfiguredBasePath() {
        val config = testAuthConfig().copy(catalogBaseUrl = "https://account.example.test/catalog")
        assertTrue(config.acceptsCatalogApiTarget("https://account.example.test/catalog/v1/media?type=LIVE"))
        assertFalse(config.acceptsCatalogApiTarget("https://account.example.test/v1/media"))
        assertFalse(config.acceptsCatalogApiTarget("https://account.example.test/catalog-other/v1/media"))
    }
}
