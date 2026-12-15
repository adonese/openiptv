package dev.mohamed.openiptv.debug

import android.content.Intent
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DebugProvisionRequestTest {
    @Test
    fun base64UrlPayloadPreservesWhitespaceAndCredentials() {
        val payload = JSONObject()
            .put("version", 1)
            .put("providerId", 42L)
            .put("type", ProviderType.CATALOG_SERVER.name)
            .put("name", "Living Room Catalog")
            .put("serverUrl", "https://catalog.example.test")
            .put("playlistUrl", "")
            .put("epgUrl", "")
            .put("userAgent", "OpenIPTV Test Agent/1.0 (TV)")
            .put("macAddress", "")
            .put("enabled", true)
            .put("syncIntervalHours", 12)
            .put("syncImmediately", false)
            .put("username", "reader")
            .put("password", " password with intentional spaces ")
            .put("accessToken", "test-token_0123456789")
            .put("userId", "")
            .put(
                "customHeaders",
                JSONObject().put("X-Test", "header value; punctuation=(kept)"),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
        val encoded = Base64.encodeToString(
            payload,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
        assertTrue(encoded.matches(Regex("[A-Za-z0-9_-]+")))

        val request = Intent()
            .putExtra(DebugProvisionReceiver.PAYLOAD_EXTRA, encoded)
            .debugProvisionRequest()

        assertEquals(42L, request.providerId)
        assertEquals(ProviderType.CATALOG_SERVER, request.type)
        assertEquals("Living Room Catalog", request.name)
        assertEquals("OpenIPTV Test Agent/1.0 (TV)", request.userAgent)
        assertEquals(12, request.syncIntervalHours)
        assertEquals(false, request.syncImmediately)
        assertEquals(
            ProviderSecrets(
                username = "reader",
                password = " password with intentional spaces ",
                accessToken = "test-token_0123456789",
                customHeaders = mapOf("X-Test" to "header value; punctuation=(kept)"),
            ),
            request.secrets,
        )
    }

    @Test
    fun legacyExtrasRemainAvailableForDirectAdbDebugging() {
        val request = Intent()
            .putExtra("type", ProviderType.CATALOG_SERVER.name)
            .putExtra("serverUrl", "https://catalog.example.test")
            .putExtra("accessToken", "direct-adb-token")
            .debugProvisionRequest()

        assertEquals(ProviderType.CATALOG_SERVER, request.type)
        assertEquals("https://catalog.example.test", request.serverUrl)
        assertEquals("direct-adb-token", request.secrets.accessToken)
        assertEquals(null, request.syncIntervalHours)
    }
}
