package dev.mohamed.openiptv.account

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountModelsTest {
    @Test
    fun parsesLiveBootstrapShapeIncludingTrustedAccountIdentity() {
        val raw = """
            {
              "sync_version": 1,
              "account": {
                "subject": "keycloak-subject",
                "name": "Mohamed",
                "email": "person@example.test"
              },
              "providers": [{
                "id": "provider-1",
                "display_name": "Living room",
                "kind": "xtream",
                "configuration": {
                  "endpoint": "http://provider.example.test:8080",
                  "username": "provider-user",
                  "password": "provider-password",
                  "extra": {"output": "ts"}
                },
                "revision": 7,
                "created_at": "2026-08-17T12:00:00Z",
                "updated_at": "2026-08-17T12:00:00Z"
              }],
              "provider_setup_url": "https://catalog.example.invalid/account/portal/providers?source=tv"
            }
        """.trimIndent()

        val bootstrap = AccountBootstrap.parse(raw)

        assertEquals("keycloak-subject", bootstrap.accountSubject)
        assertEquals("Mohamed", bootstrap.accountName)
        assertEquals("person@example.test", bootstrap.accountEmail)
        assertEquals(1, bootstrap.syncVersion)
        assertEquals("provider-password", bootstrap.providers.single().password)
        assertEquals("ts", bootstrap.providers.single().extra["output"])
    }

    @Test
    fun rejectsBootstrapWithoutSubjectOrWithDuplicateProviderIds() {
        val provider = """
            {"id":"duplicate","display_name":"P","kind":"m3u",
             "configuration":{"endpoint":"https://provider.example.test/list.m3u"},"revision":1}
        """.trimIndent()
        val missingSubject = """
            {"sync_version":1,"account":{"name":"Name"},"providers":[],
             "provider_setup_url":"https://account.example.test/portal/providers"}
        """.trimIndent()
        val duplicate = """
            {"sync_version":1,"account":{"subject":"sub"},
             "providers":[$provider,$provider],
             "provider_setup_url":"https://account.example.test/portal/providers"}
        """.trimIndent()

        assertThrows(AccountPayloadException::class.java) { AccountBootstrap.parse(missingSubject) }
        assertThrows(AccountPayloadException::class.java) { AccountBootstrap.parse(duplicate) }
    }

    @Test
    fun diagnosticsRedactTokensBodiesAndProviderCredentials() {
        val tokens = TokenBundle(
            clientId = "openiptv-mobile",
            accessToken = "access-secret",
            refreshToken = "refresh-secret",
            idToken = "identity-secret",
            tokenType = "Bearer",
            scope = "openid",
            accessExpiresAtEpochSeconds = 2000,
            refreshExpiresAtEpochSeconds = 3000,
        )
        val provider = RemoteProviderProfile(
            id = "provider-id",
            displayName = "Private name",
            kind = "xtream",
            endpoint = "https://provider.example.test",
            username = "private-user",
            password = "private-password",
            extra = mapOf("api_key" to "private-extra"),
            revision = 1,
        )
        val response = HttpResult(400, "response-secret")

        val diagnostic = listOf(tokens, provider, response).joinToString()
        listOf(
            "access-secret",
            "refresh-secret",
            "identity-secret",
            "Private name",
            "private-user",
            "private-password",
            "private-extra",
            "response-secret",
        ).forEach { assertFalse(diagnostic.contains(it)) }
        assertTrue(diagnostic.contains("<redacted>"))
        assertEquals("access-secret", TokenBundle.fromJson(tokens.toJson()).accessToken)
        assertEquals("private-password", RemoteProviderProfile.fromSnapshot(provider.toJson()).password)
    }

    @Test
    fun rejectsNonStringProviderOptions() {
        val snapshot = JSONObject()
            .put("id", "provider")
            .put("display_name", "Provider")
            .put("kind", "m3u")
            .put("endpoint", "https://provider.example.test/list.m3u")
            .put("revision", 1)
            .put("extra", JSONObject().put("retry", 3))

        assertThrows(AccountPayloadException::class.java) {
            RemoteProviderProfile.fromSnapshot(snapshot)
        }
    }
}
