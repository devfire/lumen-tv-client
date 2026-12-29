package com.lumen.tv

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import com.lumen.tv.ui.PairingEvent
import com.lumen.tv.ui.PairingViewModel
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun json(body: String, code: Int = 200): MockResponse =
    MockResponse().setResponseCode(code)
        .addHeader("Content-Type", "application/json")
        .setBody(body.trimIndent())

/**
 * Pairing cadence, terminal errors, rate limits, and persist-before-navigate.
 * Bounded `advanceTimeBy` only: the expiry ticker never terminates.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PairingViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var storeScope: CoroutineScope
    private lateinit var store: SessionStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = PreferenceDataStoreFactory.create(scope = storeScope) {
            File(tmp.root, "pair-${System.nanoTime()}.preferences_pb")
        }
        store = SessionStore(ApplicationProvider.getApplicationContext(), prefs, testTokenCrypto())
    }

    @After
    fun tearDown() {
        server.shutdown()
        storeScope.cancel()
        Dispatchers.resetMain()
    }

    private fun vm(onApproved: () -> Unit = {}): PairingViewModel {
        val api = LumenApi(server.url("/"), directOkHttpClient())
        return PairingViewModel(
            api,
            store,
            server.url("/").toString(),
            io = Dispatchers.Main,
            onApproved = onApproved,
        )
    }

    @Test
    fun approvedPersistsTokenBeforeEvent() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"device_code":"dc","user_code":"AB-CD","verify_url":"/pair","expires_in":600,"interval":1}"""))
        server.enqueue(json("""{"status":"pending","interval":1}"""))
        server.enqueue(json("""{"status":"approved","device_id":7,"device_name":"Den","device_token":"tok-1"}"""))

        var navigated = false
        val viewModel = vm { navigated = true }
        val events = mutableListOf<PairingEvent>()
        backgroundScope.launch { viewModel.events.collect { events += it } }
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf(PairingEvent.Approved), events)
        assertTrue(navigated)
        // Persisted before the event was emitted (setPairing suspends to disk).
        assertEquals("tok-1", store.session.first().deviceToken)
        assertEquals(7L, store.session.first().deviceId)
    }

    @Test
    fun rateLimitedPollRespectsRetryAfter() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"device_code":"dc","user_code":"AB-CD","verify_url":"/pair","expires_in":600,"interval":1}"""))
        server.enqueue(
            MockResponse().setResponseCode(429)
                .addHeader("Retry-After", "7")
                .addHeader("Content-Type", "application/json")
                .setBody("""{"error":{"code":"rate_limited","message":"slow"}}"""),
        )
        server.enqueue(json("""{"status":"approved","device_id":1,"device_name":"D","device_token":"t"}"""))

        val viewModel = vm()
        val events = mutableListOf<PairingEvent>()
        backgroundScope.launch { viewModel.events.collect { events += it } }
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(3, server.requestCount)
        assertEquals(listOf(PairingEvent.Approved), events)
        assertNotNull(store.session.first().deviceToken)
    }

    @Test
    fun serverErrorDuringPollKeepsTheCode() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"device_code":"dc","user_code":"AB-CD","verify_url":"/pair","expires_in":600,"interval":1}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(json("""{"status":"approved","device_id":1,"device_name":"D","device_token":"t"}"""))

        var navigated = false
        vm { navigated = true }
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()

        assertTrue(navigated)
        assertEquals("t", store.session.first().deviceToken)
    }

    @Test
    fun startPairPopulatesHumanReadableVerifyUrl() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"device_code":"dc","user_code":"AB-CD","verify_url":"/pair","expires_in":600,"interval":5}"""))
        server.enqueue(json("""{"status":"approved","device_id":1,"device_name":"Den","device_token":"tok"}"""))

        val viewModel = vm()
        runCurrent()

        val expectedBase = server.url("/pair").toString()
        assertEquals("AB-CD", viewModel.state.value.userCode)
        assertEquals(expectedBase, viewModel.state.value.verifyUrl)
        assertEquals("$expectedBase?code=AB-CD", viewModel.state.value.qrContent)
        assertFalse(viewModel.state.value.reconnecting)
    }

    @Test
    fun startPairNetworkErrorDoesNotShowReconnecting() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val deadUrl = server.url("/")
        server.shutdown()

        val api = LumenApi(deadUrl, directOkHttpClient())
        val viewModel = PairingViewModel(
            api,
            store,
            deadUrl.toString(),
            io = Dispatchers.Main,
        )
        runCurrent()

        assertFalse(viewModel.state.value.loading)
        assertFalse(viewModel.state.value.reconnecting)
        assertEquals("No connection. Check the server address.", viewModel.state.value.statusMessage)
    }
}
