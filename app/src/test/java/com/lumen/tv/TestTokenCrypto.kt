package com.lumen.tv

import com.lumen.tv.data.AesGcmTokenCrypto
import com.lumen.tv.data.TokenCrypto
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * JVM-backed AES-256-GCM [TokenCrypto] for Robolectric unit tests (where the
 * AndroidKeyStore JCA provider is unavailable). Exercises the exact same
 * [AesGcmTokenCrypto] framing, random IVs, and authentication tag logic as production.
 */
fun testTokenCrypto(
    key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(),
): TokenCrypto = AesGcmTokenCrypto(keyProvider = { key }, existingKey = { key })
