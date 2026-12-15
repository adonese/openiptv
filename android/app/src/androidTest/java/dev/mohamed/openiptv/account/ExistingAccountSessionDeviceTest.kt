package dev.mohamed.openiptv.account

import android.content.Context
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in physical-device gate for a provisioned Fire TV. Generic emulators do not carry an
 * account, so the assertion is armed only by the rollback-safe canary runner.
 */
@RunWith(AndroidJUnit4::class)
class ExistingAccountSessionDeviceTest {
    /**
     * Explicit, one-purpose credential maintenance for the provisioned Fire TV.
     *
     * This is intentionally excluded from the normal canary: it rotates the refresh capability,
     * persists the replacement before making any follow-up request, and is armed only while the
     * operator is establishing a new rollback baseline.
     */
    @Test
    fun storedSessionRefreshesAndAuthorizesAccountEndpointForCanaryBaseline() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString(ALLOW_ACCOUNT_REFRESH_ARGUMENT) != "true") {
            return
        }

        val context = instrumentation.targetContext.applicationContext
        val storedTokens = readCurrentTokensWithoutMutation(context)
        assertNotNull("The provisioned device has no stored account capability", storedTokens)
        val config = AccountAuthConfig.from(context)
        val refreshed = KeycloakDeviceClient(config).refresh(
            TokenBundle.fromJson(JSONObject(requireNotNull(storedTokens))),
        )
        // A rotating identity service may invalidate the old refresh token as soon as refresh
        // succeeds. Persist its replacement before any later network assertion can fail.
        EncryptedAccountStore(context).put(TOKENS_RECORD, refreshed.toJson().toString())
        assertTrue(
            "The refreshed access capability is too short-lived for a rollback baseline",
            !refreshed.accessNeedsRefresh() &&
                refreshed.accessExpiresAtEpochSeconds > epochSeconds() + SAFE_PROBE_WINDOW_SECONDS,
        )
        val response = AccountHttpClient().get(
            "${config.catalogBaseUrl}/v1/me/subtitle-preferences?limit=1",
            bearer = refreshed.accessToken,
        )
        assertEquals(
            "The signed-in subtitle preference endpoint rejected the refreshed capability",
            200,
            response.status,
        )
        assertNotNull(
            "The signed-in subtitle preference endpoint returned an invalid list contract",
            JSONObject(response.body).optJSONArray("items"),
        )
    }

    @Test
    fun storedSessionAuthorizesAccountEndpointWithoutRefreshingTokens() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString(REQUIRE_EXISTING_ACCOUNT_ARGUMENT) != "true") {
            return
        }

        val context = instrumentation.targetContext.applicationContext
        val storedTokens = readCurrentTokensWithoutMutation(context)
        assertNotNull("The provisioned device has no stored account capability", storedTokens)
        val tokens = TokenBundle.fromJson(JSONObject(requireNotNull(storedTokens)))
        assertTrue(
            "The stored access capability lacks the safe lifetime required by a non-rotating canary probe",
            !tokens.accessNeedsRefresh() &&
                tokens.accessExpiresAtEpochSeconds > epochSeconds() + SAFE_PROBE_WINDOW_SECONDS,
        )
        val config = AccountAuthConfig.from(context)
        val response = AccountHttpClient().get(
            "${config.catalogBaseUrl}/v1/me/subtitle-preferences?limit=1",
            bearer = tokens.accessToken,
        )
        assertEquals(
            "The signed-in subtitle preference endpoint rejected the stored access capability",
            200,
            response.status,
        )
        assertNotNull(
            "The signed-in subtitle preference endpoint returned an invalid list contract",
            JSONObject(response.body).optJSONArray("items"),
        )
    }

    /** Reads the authenticated v2 record directly so this gate cannot trigger lazy re-encryption. */
    private fun readCurrentTokensWithoutMutation(context: Context): String? {
        val encoded = context.getSharedPreferences(PREFERENCE_NAME, Context.MODE_PRIVATE)
            .getString(TOKENS_RECORD, null)
            ?: return null
        return try {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            require(payload.size > 2 + GCM_TAG_BYTES)
            require(payload[0].toInt() and 0xff == FORMAT_VERSION)
            val ivSize = payload[1].toInt() and 0xff
            require(ivSize in MIN_IV_BYTES..MAX_IV_BYTES)
            require(payload.size > 2 + ivSize + GCM_TAG_BYTES)
            val keyAlias = "${context.packageName}.$KEY_ALIAS_SUFFIX"
            val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            val key = requireNotNull(keyStore.getKey(keyAlias, null) as? SecretKey)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(
                    GCM_TAG_BITS,
                    payload.copyOfRange(2, 2 + ivSize),
                ),
            )
            cipher.updateAAD("$keyAlias\u0000$TOKENS_RECORD".toByteArray(Charsets.UTF_8))
            cipher.doFinal(payload.copyOfRange(2 + ivSize, payload.size))
                .toString(Charsets.UTF_8)
        } catch (_: Exception) {
            throw AssertionError("The stored account capability is unavailable to a read-only canary")
        }
    }

    private fun epochSeconds(): Long = System.currentTimeMillis() / 1_000L

    private companion object {
        const val ALLOW_ACCOUNT_REFRESH_ARGUMENT = "openiptv.allowAccountRefresh"
        const val REQUIRE_EXISTING_ACCOUNT_ARGUMENT = "openiptv.requireExistingAccount"
        const val TOKENS_RECORD = "tokens"
        const val PREFERENCE_NAME = "openiptv_account_secure_v1"
        const val KEY_ALIAS_SUFFIX = "openiptv.account.v1"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val FORMAT_VERSION = 2
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        const val MIN_IV_BYTES = 12
        const val MAX_IV_BYTES = 32
        const val SAFE_PROBE_WINDOW_SECONDS = 120L
    }
}
