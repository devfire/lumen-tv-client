package com.lumen.tv.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts and decrypts the device bearer token stored in Preferences DataStore. */
interface TokenCrypto {
    fun encrypt(plaintext: String): String

    /** Never creates, replaces or deletes a key. */
    fun decrypt(ciphertext: String): Decryption
}

sealed interface Decryption {
    /** Deliberately not a data class: its `toString` must not print the token. */
    class Ok(val token: String) : Decryption

    /** The ciphertext can never be read: it is damaged, or its key is gone or replaced. */
    data object Corrupt : Decryption

    /** The keystore failed; the same ciphertext may be readable later. */
    data object Unavailable : Decryption
}

/**
 * AES-256-GCM token encryption backed by a [SecretKey] provider.
 *
 * Wire format: `"enc:v1:" + Base64(ivLenByte || iv || ciphertextWithTag)`.
 */
internal class AesGcmTokenCrypto(
    /** The key to encrypt with, created if needed. */
    private val keyProvider: () -> SecretKey,
    /** The key to decrypt with, or null if there is none. */
    private val existingKey: () -> SecretKey?,
    private val onKeyInvalidated: (() -> Unit)? = null,
) : TokenCrypto {

    override fun encrypt(plaintext: String): String {
        val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
        val cipher = try {
            initEncryptCipher(keyProvider())
        } catch (e: GeneralSecurityException) {
            if (onKeyInvalidated != null) {
                onKeyInvalidated.invoke()
                initEncryptCipher(keyProvider())
            } else {
                throw e
            }
        }
        val iv = cipher.iv
        require(iv != null && iv.size in 12..16) { "Unexpected GCM IV length: ${iv?.size}" }
        val encrypted = cipher.doFinal(plainBytes)
        val payload = ByteArray(1 + iv.size + encrypted.size)
        payload[0] = iv.size.toByte()
        iv.copyInto(payload, destinationOffset = 1)
        encrypted.copyInto(payload, destinationOffset = 1 + iv.size)
        return PREFIX + Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertext: String): Decryption {
        if (!ciphertext.startsWith(PREFIX)) return Decryption.Corrupt
        val encoded = ciphertext.removePrefix(PREFIX)
        val payload = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return Decryption.Corrupt
        }
        if (payload.size < 1 + MIN_IV_BYTES + GCM_TAG_BYTES) return Decryption.Corrupt
        val ivLen = payload[0].toInt() and 0xFF
        if (ivLen !in MIN_IV_BYTES..MAX_IV_BYTES) return Decryption.Corrupt
        if (payload.size <= 1 + ivLen + GCM_TAG_BYTES - 1) return Decryption.Corrupt
        val iv = payload.copyOfRange(1, 1 + ivLen)
        val body = payload.copyOfRange(1 + ivLen, payload.size)
        return try {
            val key = existingKey() ?: return Decryption.Corrupt
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            Decryption.Ok(String(cipher.doFinal(body), Charsets.UTF_8))
        } catch (_: AEADBadTagException) {
            Decryption.Corrupt
        } catch (e: GeneralSecurityException) {
            unavailable(e)
        } catch (e: ProviderException) {
            unavailable(e)
        } catch (e: IOException) {
            unavailable(e)
        }
    }

    private fun unavailable(cause: Exception): Decryption {
        Log.w("TokenCrypto", "Keystore unavailable; keeping the stored token", cause)
        return Decryption.Unavailable
    }

    private fun initEncryptCipher(key: SecretKey): Cipher =
        Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
        }

    companion object {
        const val PREFIX = "enc:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val MIN_IV_BYTES = 12
        private const val MAX_IV_BYTES = 16
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    }
}

/**
 * Hardware/OS-backed AES-256-GCM encryption via Android Keystore.
 *
 * Key material never leaves the Android Keystore and is non-exportable.
 */
class AndroidKeystoreTokenCrypto(
    private val alias: String = DEFAULT_ALIAS,
) : TokenCrypto {
    private val lock = Any()
    private val delegate = AesGcmTokenCrypto(
        keyProvider = ::getOrCreateKey,
        existingKey = ::findKey,
        onKeyInvalidated = ::deleteKey,
    )

    override fun encrypt(plaintext: String): String = delegate.encrypt(plaintext)

    override fun decrypt(ciphertext: String): Decryption = delegate.decrypt(ciphertext)

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun findKey(): SecretKey? = synchronized(lock) {
        loadKeyStore().getKey(alias, null) as? SecretKey
    }

    private fun getOrCreateKey(): SecretKey = synchronized(lock) {
        val keyStore = loadKeyStore()
        val existing = try {
            keyStore.getKey(alias, null) as? SecretKey
        } catch (_: UnrecoverableKeyException) {
            keyStore.deleteEntry(alias)
            null
        }
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    private fun deleteKey() = synchronized(lock) {
        runCatching {
            val keyStore = loadKeyStore()
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_ALIAS = "lumen_tv_device_token_v1"
    }
}
