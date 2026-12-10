package com.lumen.tv

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.DEFAULT_SIZE
import com.lumen.tv.data.SessionStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** DataStore behavior: token persistence ordering, defaults, clamps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SessionStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var storeScope: CoroutineScope

    private fun store(file: File = File(tmp.root, "s-${System.nanoTime()}.preferences_pb")): SessionStore {
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = PreferenceDataStoreFactory.create(scope = storeScope) { file }
        return SessionStore(ApplicationProvider.getApplicationContext(), prefs)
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
    fun refreshCacheLoadsServerOriginAndToken() = runTest {
        val file = File(tmp.root, "origin-${System.nanoTime()}.preferences_pb")
        val s1 = store(file)
        s1.setServerUrl("http://192.168.1.50:8080/")
        s1.setPairing("tok-9", 9L, "Living Room")
        storeScope.cancel()

        val s2 = store(file)
        assertNull(s2.cachedToken)
        assertNull(s2.cachedServerOrigin)
        s2.refreshCache()
        assertEquals("tok-9", s2.cachedToken)
        assertEquals("http://192.168.1.50:8080/", s2.cachedServerOrigin?.toString())
        storeScope.cancel()
    }

    @Test
    fun defaultsAndClamps() = runTest {
        val s = store()
        val snap = s.session.first()
        assertEquals("", snap.serverUrl)
        assertNull(snap.deviceToken)
        assertEquals(DEFAULT_SIZE, snap.sizeBucket)
        assertEquals(5, snap.intervalSecs)

        s.setIntervalSecs(500)
        assertEquals(120, s.session.first().intervalSecs)
        s.setIntervalSecs(1)
        assertEquals(5, s.session.first().intervalSecs)

        s.setSizeBucket("nope")
        assertEquals(DEFAULT_SIZE, s.session.first().sizeBucket)
        s.setSizeBucket("4k")
        assertEquals("4k", s.session.first().sizeBucket)

        s.setPosition(41)
        assertEquals(41L, s.session.first().position)

        s.setPairing("t", 1, "n")
        s.clearToken()
        assertNull(s.session.first().deviceToken)
        assertNull(s.cachedToken)
        storeScope.cancel()
    }
}
