package dev.mohamed.openiptv.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import dev.mohamed.openiptv.domain.ProviderSecrets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

class StoredProviderCredentialsUnavailableException :
    IllegalStateException("Stored provider credentials are unavailable; edit and save this provider to replace them")

class PreparedProviderSecret internal constructor(internal val ciphertext: String)

interface ProviderSecretStore {
    fun prepare(value: ProviderSecrets): PreparedProviderSecret
    fun materialize(providerId: Long, prepared: PreparedProviderSecret)
    fun get(providerId: Long): ProviderSecrets
    fun delete(providerId: Long)

    fun put(providerId: Long, value: ProviderSecrets) = materialize(providerId, prepare(value))
}

class SecretVault internal constructor(
    context: Context,
    private val pendingMutation: (Long) -> ProviderSecretMutation?,
) : ProviderSecretStore {
    constructor(context: Context) : this(context, { null })

    private val preferences = context.getSharedPreferences("provider_secrets", Context.MODE_PRIVATE)
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun prepare(value: ProviderSecrets): PreparedProviderSecret {
        val json = JSONObject()
            .put("username", value.username)
            .put("password", value.password)
            .put("accessToken", value.accessToken)
            .put("userId", value.userId)
            .put("customHeaders", JSONObject(value.customHeaders))
            .toString()
        return PreparedProviderSecret(encrypt(json))
    }

    override fun materialize(providerId: Long, prepared: PreparedProviderSecret) {
        if (!preferences.edit().putString(providerId.toString(), prepared.ciphertext).commit()) {
            throw ProviderSecretWriteException()
        }
    }

    override fun get(providerId: Long): ProviderSecrets {
        val mutation = pendingMutation(providerId)
        if (mutation?.operation == ProviderSecretMutationOperation.DELETE) {
            throw StoredProviderCredentialsUnavailableException()
        }
        val encrypted = mutation?.targetCiphertext
            ?: preferences.getString(providerId.toString(), null)
            ?: return ProviderSecrets()
        val json = try {
            JSONObject(decrypt(encrypted))
        } catch (failure: Exception) {
            // Never downgrade an unreadable encrypted record to anonymous access: that turns a
            // local credential problem into a misleading provider authentication failure. Do not
            // attach the parser/crypto exception because some JSON errors include input content.
            Log.w(TAG, "Stored provider credentials could not be read (${failure.javaClass.simpleName})")
            throw StoredProviderCredentialsUnavailableException()
        }
        val headersObject = json.optJSONObject("customHeaders")
        val headers = buildMap {
            headersObject?.keys()?.forEach { key -> put(key, headersObject.optString(key)) }
        }
        return ProviderSecrets(
            username = json.optString("username"),
            password = json.optString("password"),
            accessToken = json.optString("accessToken"),
            userId = json.optString("userId"),
            customHeaders = headers,
        )
    }

    override fun delete(providerId: Long) {
        if (!preferences.edit().remove(providerId.toString()).commit()) {
            throw ProviderSecretWriteException()
        }
    }

    private fun encrypt(raw: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = cipher.iv + cipher.doFinal(raw.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        require(payload.size > IV_BYTES) { "Invalid encrypted secret" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, payload.copyOfRange(0, IV_BYTES)))
        return cipher.doFinal(payload.copyOfRange(IV_BYTES, payload.size)).toString(Charsets.UTF_8)
    }

    private fun key(): SecretKey {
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

    companion object {
        private const val TAG = "OpenIPTV/SecretVault"
        private const val KEY_ALIAS = "open_iptv_provider_secrets_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
    }
}

class ProviderSecretWriteException :
    IllegalStateException("Provider credential finalization is pending and will be retried")
