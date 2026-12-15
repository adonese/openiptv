package dev.mohamed.openiptv.account

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small encrypted state store for account credentials and secret-bearing transition journals.
 *
 * This intentionally uses a different preference file and Android Keystore alias from the
 * existing provider vault. Installing the account feature therefore cannot rewrite or invalidate
 * credentials already used by an upgraded OpenIPTV installation. Older provider-ownership
 * records are read only as a migration source for [AccountProviderOwnershipStore].
 */
internal class EncryptedAccountStore internal constructor(
    context: Context,
    private val preferenceName: String = PREFERENCE_NAME,
    private val keyAlias: String = "${context.packageName}.$KEY_ALIAS_SUFFIX",
) : AccountStateStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        preferenceName,
        Context.MODE_PRIVATE,
    )
    private val keyStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
    }

    @Synchronized
    override fun put(key: String, value: String) {
        requireRecordName(key)
        val encoded = Base64.encodeToString(encrypt(key, value), Base64.NO_WRAP)
        if (!preferences.edit().putString(key, encoded).commit()) {
            throw AccountStorageException("Secure account state could not be persisted")
        }
    }

    @Synchronized
    override fun get(key: String): String? {
        requireRecordName(key)
        val encoded = preferences.getString(key, null) ?: return null
        val payload = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            throw AccountStorageException("Secure account state is unreadable")
        }
        if (payload.isEmpty() || payload.size > MAX_ENCRYPTED_BYTES) {
            throw AccountStorageException("Secure account state is unreadable")
        }
        return try {
            if (payload[0].toInt() and 0xff == FORMAT_VERSION) {
                decryptCurrent(key, payload)
            } else {
                // Compatibility with the initial engineering bundle. Successful reads are
                // immediately rebound to the record name using the authenticated v2 format.
                decryptLegacy(payload).also { put(key, it) }
            }
        } catch (error: AccountStorageException) {
            throw error
        } catch (_: Exception) {
            // Do not silently delete a record. In particular, deleting ownership metadata after a
            // transient keystore failure could later make an account-created provider look local.
            throw AccountStorageException("Secure account state is unavailable")
        }
    }

    @Synchronized
    override fun remove(vararg keys: String) {
        if (keys.isEmpty()) return
        keys.forEach(::requireRecordName)
        val editor = preferences.edit()
        keys.forEach(editor::remove)
        if (!editor.commit()) {
            throw AccountStorageException("Secure account state could not be updated")
        }
    }

    /** Clears only account state. Existing provider credentials use another alias and survive. */
    @Synchronized
    fun resetAccountState() {
        if (!preferences.edit().clear().commit()) {
            throw AccountStorageException("Secure account state could not be reset")
        }
        runCatching {
            if (keyStore.containsAlias(keyAlias)) keyStore.deleteEntry(keyAlias)
        }.getOrElse {
            throw AccountStorageException("Secure account key could not be reset")
        }
    }

    private fun encrypt(name: String, value: String): ByteArray {
        val plaintext = value.toByteArray(Charsets.UTF_8)
        require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "Account state record is too large" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad(name))
        val encrypted = cipher.doFinal(plaintext)
        val iv = cipher.iv
        check(iv.size in MIN_IV_BYTES..MAX_IV_BYTES) { "Unexpected account state IV length" }
        return ByteArray(2 + iv.size + encrypted.size).also { payload ->
            payload[0] = FORMAT_VERSION.toByte()
            payload[1] = iv.size.toByte()
            System.arraycopy(iv, 0, payload, 2, iv.size)
            System.arraycopy(encrypted, 0, payload, 2 + iv.size, encrypted.size)
        }
    }

    private fun decryptCurrent(name: String, payload: ByteArray): String {
        if (payload.size < 2 + MIN_IV_BYTES + GCM_TAG_BYTES) unreadable()
        val ivSize = payload[1].toInt() and 0xff
        if (ivSize !in MIN_IV_BYTES..MAX_IV_BYTES || payload.size <= 2 + ivSize + GCM_TAG_BYTES) {
            unreadable()
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(GCM_TAG_BITS, payload.copyOfRange(2, 2 + ivSize)),
        )
        cipher.updateAAD(aad(name))
        return cipher.doFinal(payload.copyOfRange(2 + ivSize, payload.size)).decodePlaintext()
    }

    private fun decryptLegacy(payload: ByteArray): String {
        val ivSize = payload[0].toInt() and 0xff
        if (ivSize !in MIN_IV_BYTES..MAX_IV_BYTES || payload.size <= 1 + ivSize + GCM_TAG_BYTES) {
            unreadable()
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(GCM_TAG_BITS, payload.copyOfRange(1, 1 + ivSize)),
        )
        return cipher.doFinal(payload.copyOfRange(1 + ivSize, payload.size)).decodePlaintext()
    }

    private fun ByteArray.decodePlaintext(): String {
        if (size > MAX_PLAINTEXT_BYTES) unreadable()
        return toString(Charsets.UTF_8)
    }

    private fun key(): SecretKey {
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun aad(name: String): ByteArray = "$keyAlias\u0000$name".toByteArray(Charsets.UTF_8)

    private fun requireRecordName(name: String) {
        require(name.matches(RECORD_NAME)) { "Invalid account state record name" }
    }

    private fun unreadable(): Nothing = throw AccountStorageException("Secure account state is unreadable")

    companion object {
        private const val PREFERENCE_NAME = "openiptv_account_secure_v1"
        private const val KEY_ALIAS_SUFFIX = "openiptv.account.v1"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_VERSION = 2
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val MIN_IV_BYTES = 12
        private const val MAX_IV_BYTES = 32
        private const val MAX_PLAINTEXT_BYTES = 1 shl 20
        private const val MAX_ENCRYPTED_BYTES = MAX_PLAINTEXT_BYTES + 128
        private val RECORD_NAME = Regex("^[a-z][a-z0-9_]{0,63}$")
    }
}

internal class AccountStorageException(message: String) : IllegalStateException(message)
