package com.lumen.tv

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.HttpClient
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.SizeBucket
import com.lumen.tv.ui.SettingsViewModel
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var pairedServer: MockWebServer
    private lateinit var newServer: MockWebServer
    private lateinit var storeScope: CoroutineScope
    private lateinit var store: SessionStore
    private lateinit var http: HttpClient

    @Before
    fun setUp() {
        pairedServer = MockWebServer().apply { start() }
        newServer = MockWebServer().apply { start() }
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = PreferenceDataStoreFactory.create(scope = storeScope) {
            File(tmp.root, "settings-${System.nanoTime()}.preferences_pb")
        }
        store = SessionStore(
            ApplicationProvider.getApplicationContext(),
            prefs,
            testTokenCrypto(),
            io = Dispatchers.Unconfined,
        )
        http = HttpClient(
            tokenSnapshot = { store.cachedToken },
            serverOriginSnapshot = { store.cachedServerOrigin },
        )
    }

    @After
    fun tearDown() {
        pairedServer.shutdown()
        newServer.shutdown()
        storeScope.cancel()
        Dispatchers.resetMain()
    }

    private fun json(body: String, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code)
            .addHeader("Content-Type", "application/json")
            .setBody(body)

    private fun createVm(onSignedOut: () -> Unit = {}): SettingsViewModel =
        SettingsViewModel(
            app = ApplicationProvider.getApplicationContext(),
            sessionStore = store,
            apiFor = { raw ->
                LumenApi.normalizeBaseUrl(raw)?.let { LumenApi(it, directOkHttpClient(http.client.newBuilder())) }
            },
            migrationApiFor = { raw ->
                LumenApi.normalizeBaseUrl(raw)?.let {
                    LumenApi(it, directOkHttpClient(http.clientForOrigin(it).newBuilder()))
                }
            },
            io = Dispatchers.Main,
            onSignedOut = onSignedOut,
        )

    @Test
    fun changingServerUrlDoesNotSendBearerTokenBeforeConfirmation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setServerUrl(pairedServer.url("/").toString())
        store.setPairing("secret-tok", 1L, "Den TV")

        newServer.enqueue(json("""{"status":"ok"}"""))

        val vm = createVm()
        runCurrent()

        vm.onUrlChange(newServer.url("/").toString())
        vm.save()
        runCurrent()

        // Only unauthenticated /healthz was sent; token was NEVER sent to newServer.
        assertEquals(1, newServer.requestCount)
        val req = newServer.takeRequest()
        assertEquals("/healthz", req.path)
        assertNull(req.getHeader("Authorization"))
        assertEquals(newServer.url("/").toString(), vm.state.value.pendingMigrationUrl)
    }

    @Test
    fun switchServerAndRepairNeverSendsOldToken() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setServerUrl(pairedServer.url("/").toString())
        store.setPairing("secret-tok", 1L, "Den TV")
        newServer.enqueue(json("""{"status":"ok"}"""))
        pairedServer.enqueue(MockResponse().setResponseCode(204)) // Best-effort revoke on re-pair.

        var signedOut = false
        val vm = createVm(onSignedOut = { signedOut = true })
        runCurrent()

        vm.onUrlChange(newServer.url("/").toString())
        vm.save()
        runCurrent()
        vm.switchServerAndRepair()
        runCurrent()

        assertTrue(signedOut)
        assertEquals(1, newServer.requestCount) // Still only /healthz, never /v1/me.
        assertEquals(newServer.url("/").toString(), store.session.first().serverUrl)
        assertNull(store.cachedToken)
        assertNull(vm.state.value.pendingMigrationUrl)
    }

    @Test
    fun confirmMigrateTokenSendsTokenToConfirmedOriginAndUpdatesSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setServerUrl(pairedServer.url("/").toString())
        store.setPairing("secret-tok", 1L, "Den TV")
        newServer.enqueue(json("""{"status":"ok"}"""))
        newServer.enqueue(json("""{"device_id":1,"device_name":"Den TV","item_count":5,"accounts":[]}"""))

        var signedOut = false
        val vm = createVm(onSignedOut = { signedOut = true })
        runCurrent()

        vm.onUrlChange(newServer.url("/").toString())
        vm.save()
        runCurrent()
        vm.confirmMigrateToken()
        runCurrent()

        assertFalse(signedOut)
        assertEquals(2, newServer.requestCount)
        assertEquals("/healthz", newServer.takeRequest().path)
        val meReq = newServer.takeRequest()
        assertEquals("/v1/me", meReq.path)
        assertEquals("Bearer secret-tok", meReq.getHeader("Authorization"))
        assertEquals(newServer.url("/").toString(), store.session.first().serverUrl)
        assertEquals(newServer.url("/").toString(), store.cachedServerOrigin?.toString())
        assertEquals("secret-tok", store.cachedToken)
        assertNull(vm.state.value.pendingMigrationUrl)
    }

    @Test
    fun sameOriginSaveVerifiesImmediatelyWithoutMigrationPrompt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setServerUrl(pairedServer.url("/").toString())
        store.setPairing("secret-tok", 1L, "Den TV")
        pairedServer.enqueue(json("""{"status":"ok"}"""))
        pairedServer.enqueue(json("""{"device_id":1,"device_name":"Den TV","item_count":5,"accounts":[]}"""))

        val vm = createVm()
        runCurrent()
        vm.stepInterval(10)
        vm.save()
        runCurrent()

        assertNull(vm.state.value.pendingMigrationUrl)
        assertEquals(2, pairedServer.requestCount)
        assertEquals("/healthz", pairedServer.takeRequest().path)
        val meReq = pairedServer.takeRequest()
        assertEquals("/v1/me", meReq.path)
        assertEquals("Bearer secret-tok", meReq.getHeader("Authorization"))
        assertEquals(15, store.session.first().intervalSecs)
    }

    @Test
    fun sameOriginSaveUnauthorizedPersistsServerUrlAndClearsToken() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val baseUrl = pairedServer.url("/").toString()
        store.setServerUrl(baseUrl)
        store.setPairing("stale-tok", 1L, "Den TV")
        pairedServer.enqueue(json("""{"status":"ok"}"""))
        pairedServer.enqueue(
            json("""{"error":{"code":"unauthorized","message":"revoked"}}""", code = 401),
        )

        var signedOut = false
        val vm = createVm(onSignedOut = { signedOut = true })
        runCurrent()

        vm.onUrlChange(baseUrl.trimEnd('/'))
        vm.save()
        runCurrent()

        assertTrue(signedOut)
        assertEquals(baseUrl, store.session.first().serverUrl)
        assertNull(store.cachedToken)
        assertNull(store.session.first().deviceToken)
        assertFalse(vm.state.value.saving)
    }

    @Test
    fun confirmMigrateTokenUnauthorizedPersistsNewServerUrlAndClearsToken() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setServerUrl(pairedServer.url("/").toString())
        store.setPairing("secret-tok", 1L, "Den TV")
        newServer.enqueue(json("""{"status":"ok"}"""))
        newServer.enqueue(
            json("""{"error":{"code":"unauthorized","message":"unknown token"}}""", code = 401),
        )

        var signedOut = false
        val vm = createVm(onSignedOut = { signedOut = true })
        runCurrent()

        vm.onUrlChange(newServer.url("/").toString())
        vm.save()
        runCurrent()
        vm.confirmMigrateToken()
        runCurrent()

        assertTrue(signedOut)
        assertEquals(newServer.url("/").toString(), store.session.first().serverUrl)
        assertNull(store.cachedToken)
        assertNull(store.session.first().deviceToken)
        assertNull(vm.state.value.pendingMigrationUrl)
    }

    @Test
    fun savePrefsOnlyPersistsBeforeInvokingOnSaved() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = createVm()
        runCurrent()

        vm.stepInterval(15)
        vm.selectSize(SizeBucket.P720)

        var callbackRan = false
        vm.savePrefsOnly {
            callbackRan = true
        }
        // Callback must not run synchronously before DataStore write finishes.
        assertFalse(callbackRan)
        runCurrent()

        assertTrue(callbackRan)
        val session = store.session.first()
        assertEquals(20, session.intervalSecs)
        assertEquals(SizeBucket.P720, session.sizeBucket)
        assertFalse(vm.state.value.saving)
    }

    @Test
    fun doneWarnsAndSavesNothingWhenServerUrlWasEdited() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val baseUrl = pairedServer.url("/").toString()
        store.setServerUrl(baseUrl)
        store.setPairing("secret-tok", 1L, "Den TV")

        val vm = createVm()
        runCurrent()

        vm.onUrlChange(newServer.url("/").toString())
        vm.stepInterval(15)

        var saved = false
        vm.savePrefsOnly { saved = true }
        runCurrent()

        assertFalse(saved)
        assertFalse(vm.state.value.saving)
        assertEquals(
            "Server address changed — press Save to apply it before Done",
            vm.state.value.error,
        )
        val session = store.session.first()
        assertEquals(baseUrl, session.serverUrl)
        assertEquals(5, session.intervalSecs)
    }

    @Test
    fun signOutRevokesTokenOnServerBeforeClearingLocally() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setServerUrl(pairedServer.url("/").toString())
        store.setPairing("secret-tok", 1L, "Den TV")
        pairedServer.enqueue(MockResponse().setResponseCode(204))

        var signedOut = false
        val vm = createVm(onSignedOut = { signedOut = true })
        runCurrent()

        vm.signOut()
        runCurrent()

        val req = pairedServer.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/v1/me", req.path)
        assertEquals("Bearer secret-tok", req.getHeader("Authorization"))
        assertNull(store.cachedToken)
        assertTrue(signedOut)
    }
}
