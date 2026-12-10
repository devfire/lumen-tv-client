package com.lumen.tv.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts and decrypts the device bearer token stored in Preferences DataStore. */
interface TokenCrypto {
    fun encrypt(plaintext: String): String

    /** Returns the decrypted token, or null if the ciphertext is invalid or its key is gone. */
    fun decrypt(ciphertext: String): String?
}

/**
 * AES-256-GCM token encryption backed by a [SecretKey] provider.
 *
 * Wire format: `"enc:v1:" + Base64(ivLenByte || iv || ciphertextWithTag)`.
 */
internal class AesGcmTokenCrypto(
    private val keyProvider: () -> SecretKey,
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

    override fun decrypt(ciphertext: String): String? {
        if (!ciphertext.startsWith(PREFIX)) return null
        val encoded = ciphertext.removePrefix(PREFIX)
        val payload = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (payload.size < 1 + MIN_IV_BYTES + GCM_TAG_BYTES) return null
        val ivLen = payload[0].toInt() and 0xFF
        if (ivLen !in MIN_IV_BYTES..MAX_IV_BYTES) return null
        if (payload.size <= 1 + ivLen + GCM_TAG_BYTES - 1) return null
        val iv = payload.copyOfRange(1, 1 + ivLen)
        val body = payload.copyOfRange(1 + ivLen, payload.size)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(body), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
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
        onKeyInvalidated = ::deleteKey,
    )

    override fun encrypt(plaintext: String): String = delegate.encrypt(plaintext)

    override fun decrypt(ciphertext: String): String? = delegate.decrypt(ciphertext)

    private fun getOrCreateKey(): SecretKey = synchronized(lock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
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
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_ALIAS = "lumen_tv_device_token_v1"
    }
}
