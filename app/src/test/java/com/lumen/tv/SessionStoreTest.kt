package com.lumen.tv

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.memory.MemoryCache
import com.lumen.tv.data.AesGcmTokenCrypto
import com.lumen.tv.data.SizeBucket
import com.lumen.tv.data.Decryption
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.TokenCrypto
import java.io.File
import java.security.ProviderException
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** DataStore behavior: token encryption at rest, migration, cache purge, defaults, clamps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SessionStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var storeScope: CoroutineScope

    private fun store(
        file: File = File(tmp.root, "s-${System.nanoTime()}.preferences_pb"),
        crypto: TokenCrypto = testTokenCrypto(),
    ): SessionStore {
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = PreferenceDataStoreFactory.create(scope = storeScope) { file }
        return SessionStore(ApplicationProvider.getApplicationContext(), prefs, crypto)
    }

    @Test
    fun pairingPersistsBeforeReturn() = runTest {
        val s = store()
        s.refreshCache()
        assertNull(s.cachedToken)
        assertNull(s.cachedServerOrigin)
        s.setServerUrl("http://h:8080")
        assertEquals("http://h:8080/", s.cachedServerOrigin?.toString())
        s.setPairing("tok-1", 7L, "Den TV")
        // Write completed before setPairing returned: read back synchronously.
        val snap = s.session.first()
        assertEquals("tok-1", snap.deviceToken)
        assertEquals(7L, snap.deviceId)
        assertEquals("Den TV", snap.deviceName)
        assertEquals("tok-1", s.cachedToken)
        storeScope.cancel()
    }

    @Test
    fun storedServerUrlIsMigratedToItsOrigin() = runTest {
        val key = stringPreferencesKey("server_url")
        val old = preferencesOf(key to "http://admin:hunter2@192.168.1.5:8080/lumen")
        assertTrue(SessionStore.OriginOnlyServerUrl.shouldMigrate(old))
        val migrated = SessionStore.OriginOnlyServerUrl.migrate(old)
        assertEquals("http://192.168.1.5:8080/", migrated[key])
        assertFalse(SessionStore.OriginOnlyServerUrl.shouldMigrate(migrated))
    }

    @Test
    fun refreshCacheLoadsServerOriginAndToken() = runTest {
        val file = File(tmp.root, "origin-${System.nanoTime()}.preferences_pb")
        val crypto = testTokenCrypto()
        val s1 = store(file, crypto)
        s1.setServerUrl("http://192.168.1.50:8080/")
        s1.setPairing("tok-9", 9L, "Living Room")
        storeScope.cancel()

        val s2 = store(file, crypto)
        assertNull(s2.cachedToken)
        assertNull(s2.cachedServerOrigin)
        s2.refreshCache()
        assertEquals("tok-9", s2.cachedToken)
        assertEquals("http://192.168.1.50:8080/", s2.cachedServerOrigin?.toString())
        storeScope.cancel()
    }

    @Test
    fun deviceTokenIsEncryptedAtRest() = runTest {
        val file = File(tmp.root, "enc-${System.nanoTime()}.preferences_pb")
        val crypto = testTokenCrypto()
        val secret = "lumen-super-secret-bearer-token-987654"

        val c1 = crypto.encrypt(secret)
        val c2 = crypto.encrypt(secret)
        assertTrue(c1.startsWith(AesGcmTokenCrypto.PREFIX))
        assertNotEquals("Each encryption must use a fresh random IV", c1, c2)
        assertEquals(secret, (crypto.decrypt(c1) as Decryption.Ok).token)
        assertEquals(secret, (crypto.decrypt(c2) as Decryption.Ok).token)

        val s = store(file, crypto)
        s.setPairing(secret, 42L, "Bedroom TV")

        val rawDiskBytes = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(
            "Plaintext bearer token must not appear on disk",
            rawDiskBytes.contains(secret),
        )
        assertTrue(
            "Encrypted prefix should be persisted in DataStore",
            rawDiskBytes.contains(AesGcmTokenCrypto.PREFIX),
        )
        assertEquals(secret, s.session.first().deviceToken)
        storeScope.cancel()
    }

    @Test
    fun refreshCacheMigratesLegacyPlaintextToken() = runTest {
        val file = File(tmp.root, "legacy-${System.nanoTime()}.preferences_pb")
        val legacyToken = "legacy-plaintext-token-abcdef"

        // Simulate pre-encryption DataStore containing plaintext `device_token`.
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val seedPrefs = PreferenceDataStoreFactory.create(scope = seedScope) { file }
        seedPrefs.edit { it[stringPreferencesKey("device_token")] = legacyToken }
        seedScope.cancel()
        assertTrue(file.readBytes().toString(Charsets.ISO_8859_1).contains(legacyToken))

        val crypto = testTokenCrypto()
        val s = store(file, crypto)
        s.refreshCache()

        assertEquals(legacyToken, s.cachedToken)
        assertEquals(legacyToken, s.session.first().deviceToken)
        val migratedDiskBytes = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(
            "Legacy plaintext token must be scrubbed from disk after migration",
            migratedDiskBytes.contains(legacyToken),
        )
        assertTrue(migratedDiskBytes.contains(AesGcmTokenCrypto.PREFIX))
        storeScope.cancel()
    }

    @Test
    fun unreadableCiphertextClearsTokenGracefully() = runTest {
        val file = File(tmp.root, "corrupt-${System.nanoTime()}.preferences_pb")
        val s1 = store(file, testTokenCrypto())
        s1.setPairing("tok-old", 3L, "Den")
        storeScope.cancel()

        // Different key simulates keystore wipe / key invalidation.
        val s2 = store(file, testTokenCrypto())
        s2.refreshCache()
        assertNull(s2.cachedToken)
        assertNull(s2.session.first().deviceToken)
        assertNull(s2.session.first().deviceId)
        storeScope.cancel()
    }

    @Test
    fun unavailableKeystoreKeepsThePairing() = runTest {
        val file = File(tmp.root, "unavailable-${System.nanoTime()}.preferences_pb")
        val crypto = testTokenCrypto()
        store(file, crypto).setPairing("tok-keep", 3L, "Den")
        storeScope.cancel()

        val broken = store(
            file,
            AesGcmTokenCrypto(
                keyProvider = { throw ProviderException("busy") },
                existingKey = { throw ProviderException("busy") },
            ),
        )
        broken.refreshCache()
        assertNull(broken.session.first().deviceToken)
        storeScope.cancel()

        val recovered = store(file, crypto)
        recovered.refreshCache()
        assertEquals("tok-keep", recovered.cachedToken)
        storeScope.cancel()
    }

    @Test
    fun clearTokenPurgesCoilMemoryAndDiskCaches() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val imageLoader = SingletonImageLoader.get(context)

        val memCache = imageLoader.memoryCache
        assertNotNull("Expected Coil memoryCache to be configured", memCache)
        val memKey = MemoryCache.Key("http://lumen.local/v1/photos/1")
        memCache!![memKey] = MemoryCache.Value(ColorDrawable(Color.BLUE).asImage())
        assertNotNull(memCache[memKey])

        val diskCache = imageLoader.diskCache
        assertNotNull("Expected Coil diskCache to be configured", diskCache)
        val diskKey = "http://lumen.local/v1/photos/1"
        val editor = diskCache!!.openEditor(diskKey)!!
        FileSystem.SYSTEM.write(editor.data) { writeUtf8("fake-jpeg-bytes") }
        editor.commit()
        diskCache.openSnapshot(diskKey).use { snap -> assertNotNull(snap) }

        val s = store()
        s.setPairing("tok-purge", 5L, "Kitchen")
        s.clearToken()

        assertNull(s.cachedToken)
        assertNull(s.session.first().deviceToken)
        assertNull("Coil memory cache must be cleared on clearToken()", memCache[memKey])
        assertNull(
            "Coil disk cache must be cleared on clearToken()",
            diskCache.openSnapshot(diskKey),
        )
        storeScope.cancel()
    }

    @Test
    fun tokenDecryptsOnceAcrossSessionEmissions() = runTest {
        val file = File(tmp.root, "decrypt-once-${System.nanoTime()}.preferences_pb")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val base = testTokenCrypto(key)
        var decrypts = 0
        val counting = object : TokenCrypto {
            override fun encrypt(plaintext: String) = base.encrypt(plaintext)
            override fun decrypt(ciphertext: String): Decryption {
                decrypts++
                return base.decrypt(ciphertext)
            }
        }
        store(file, base).setPairing("tok-once", 1L, "n")
        storeScope.cancel()

        val s = store(file, counting)
        s.refreshCache()
        repeat(5) { s.session.first() }
        s.setIntervalSecs(15)
        s.session.first()
        s.setSizeBucket(SizeBucket.P720)
        s.session.first()
        s.settings.first()
        assertEquals("tok-once", s.session.first().deviceToken)
        assertEquals(1, decrypts)
        storeScope.cancel()
    }

    @Test
    fun manifestDisablesAllowBackup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val flags = context.applicationInfo.flags
        assertEquals(
            "android:allowBackup must be false",
            0,
            flags and ApplicationInfo.FLAG_ALLOW_BACKUP,
        )
    }

    @Test
    fun defaultsAndClamps() = runTest {
        val s = store()
        val snap = s.session.first()
        assertEquals("", snap.serverUrl)
        assertNull(snap.deviceToken)
        assertEquals(SizeBucket.P1080, snap.sizeBucket)
        assertEquals(5, snap.intervalSecs)

        s.setIntervalSecs(500)
        assertEquals(120, s.session.first().intervalSecs)
        s.setIntervalSecs(1)
        assertEquals(5, s.session.first().intervalSecs)

        // An unknown persisted wire value falls back to 1080p on read.
        assertEquals(SizeBucket.P1080, SizeBucket.fromWire("nope"))
        s.setSizeBucket(SizeBucket.K4)
        assertEquals(SizeBucket.K4, s.session.first().sizeBucket)

        s.setPairing("t", 1, "n")
        s.clearToken()
        assertNull(s.session.first().deviceToken)
        assertNull(s.cachedToken)
        storeScope.cancel()
    }

    @Test
    fun videoResumeSurvivesRestartAndClearsOnSignOut() = runTest {
        val file = File(tmp.root, "resume-${System.nanoTime()}.preferences_pb")
        val crypto = testTokenCrypto()
        val s1 = store(file, crypto)
        s1.setPairing("tok", 1, "TV")
        assertEquals(0L, s1.videoResumeMs(7L))
        s1.setVideoResumeMs(7L, 12_000L)
        assertEquals(12_000L, s1.videoResumeMs(7L))
        s1.setVideoResumeMs(7L, 0L)
        assertEquals(0L, s1.videoResumeMs(7L))
        s1.setVideoResumeMs(8L, 34_000L)
        s1.clearToken()
        assertEquals(0L, s1.videoResumeMs(8L))
        storeScope.cancel()

        // A new store over the same file sees what was persisted before the cancel.
        val s2 = store(file, crypto)
        s2.setVideoResumeMs(9L, 56_000L)
        storeScope.cancel()
        val s3 = store(file, crypto)
        assertEquals(56_000L, s3.videoResumeMs(9L))
        storeScope.cancel()
    }
}
