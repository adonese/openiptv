package dev.mohamed.openiptv.subtitle

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal data class SubtitleCredentials(
    val apiKey: String = "",
    val username: String = "",
    val password: String = "",
) {
    val hasAccount: Boolean get() = username.isNotBlank() && password.isNotBlank()
}

internal class SubtitleCredentialStore(
    context: Context,
    private val namespaceProvider: () -> String = { LEGACY_PERSONALIZATION_NAMESPACE },
    /** Service credentials are account settings shared by every household viewer. */
    private val credentialOwner: (String) -> String = { it },
) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    fun load(namespace: String = namespace()): SubtitleCredentials {
        val encrypted = preferences.getString(credentialsKey(namespace), null) ?: return SubtitleCredentials()
        val root = try {
            JSONObject(decrypt(encrypted))
        } catch (_: Exception) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.AUTHENTICATION,
                "Stored subtitle-provider credentials are unavailable; save them again",
            )
        }
        return SubtitleCredentials(
            apiKey = root.optString("apiKey").takeUnless { it == "null" }.orEmpty(),
            username = root.optString("username").takeUnless { it == "null" }.orEmpty(),
            password = root.optString("password").takeUnless { it == "null" }.orEmpty(),
        )
    }

    @Synchronized
    fun save(credentials: SubtitleCredentials, namespace: String = namespace()) {
        val raw = JSONObject()
            .put("apiKey", credentials.apiKey)
            .put("username", credentials.username)
            .put("password", credentials.password)
            .toString()
        val saved = try {
            preferences.edit().putString(credentialsKey(namespace), encrypt(raw)).commit()
        } catch (_: Exception) {
            false
        }
        if (!saved) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "Unable to save subtitle-provider credentials securely",
            )
        }
    }

    @Synchronized
    fun clear(namespace: String = namespace()) {
        if (!preferences.edit().remove(credentialsKey(namespace)).commit()) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "Unable to remove subtitle-provider credentials",
            )
        }
    }

    fun namespace(): String = namespaceProvider()

    private fun credentialsKey(namespace: String): String {
        require(namespace == LEGACY_PERSONALIZATION_NAMESPACE || namespace.isAccountPersonalizationNamespace())
        if (namespace == LEGACY_PERSONALIZATION_NAMESPACE) return CREDENTIALS_KEY
        val owner = credentialOwner(namespace).takeIf(String::isAccountPersonalizationNamespace) ?: namespace
        return "$CREDENTIALS_KEY:$owner"
    }

    private fun encrypt(raw: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val payload = cipher.iv + cipher.doFinal(raw.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        require(payload.size > IV_BYTES) { "Invalid encrypted subtitle credential" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            GCMParameterSpec(AUTHENTICATION_TAG_BITS, payload.copyOfRange(0, IV_BYTES)),
        )
        return cipher.doFinal(payload.copyOfRange(IV_BYTES, payload.size)).toString(Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFERENCES_NAME = "subtitle_provider_credentials"
        const val CREDENTIALS_KEY = "opensubtitles"
        const val KEY_ALIAS = "open_iptv_subtitle_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val AUTHENTICATION_TAG_BITS = 128
        const val IV_BYTES = 12
    }
}
