package com.lumen.tv

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import com.lumen.tv.discovery.DiscoveredServer
import com.lumen.tv.discovery.LumenDiscovery
import com.lumen.tv.ui.ServerUrlViewModel
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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

/** Discovery mapping, healthz gating, and manual connect persistence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ServerUrlViewModelTest {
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
            File(tmp.root, "setup-${System.nanoTime()}.preferences_pb")
        }
        store = SessionStore(ApplicationProvider.getApplicationContext(), prefs, testTokenCrypto())
    }

    @After
    fun tearDown() {
        server.shutdown()
        storeScope.cancel()
        Dispatchers.resetMain()
    }

    private fun vm(
        onConnected: () -> Unit = {},
    ): ServerUrlViewModel {
        val api = LumenApi(server.url("/"), directOkHttpClient())
        return ServerUrlViewModel(
            ApplicationProvider.getApplicationContext(),
            store,
            apiFor = { api },
            discoveryFactory = { _, onFound ->
                FakeDiscovery { onFound(DiscoveredServer("h", 1)) }
            },
            io = Dispatchers.Main,
            onConnected = onConnected,
        )
    }

    @Test
    fun discoveredServerValidatedAndListed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"ready"}"""))

        val viewModel = vm()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue(viewModel.state.value.servers.any { it.ready })
    }

    @Test
    fun badHealthzDropsCandidate() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // Both probes (https, then http) fail healthz.
        server.enqueue(json("""{"status":"nope"}""", code = 500))
        server.enqueue(json("""{"status":"nope"}""", code = 500))

        val viewModel = vm()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue(viewModel.state.value.servers.isEmpty())
    }

    @Test
    fun scanTimeoutReportsEmpty() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // Discovery check fails both probes fast instead of timing out.
        server.enqueue(json("""{"status":"nope"}""", code = 500))
        server.enqueue(json("""{"status":"nope"}""", code = 500))
        val viewModel = vm()
        runCurrent()
        assertEquals(false, viewModel.state.value.scanned)
        advanceTimeBy(com.lumen.tv.discovery.SCAN_TIMEOUT_MS + 1)
        runCurrent()
        assertEquals(true, viewModel.state.value.scanned)
    }

    @Test
    fun manualConnectPersistsValidatedUrl() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"ready"}"""))
        var connected = false
        val viewModel = vm(onConnected = { connected = true })
        // The fake discovery validation consumes the first ok/ready pair;
        // manual connect validates against this second pair.
        server.enqueue(json("{\"status\":\"ok\"}"))
        server.enqueue(json("{\"status\":\"ready\"}"))

        viewModel.connect("http://anything:1")
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue(connected)
        assertEquals(server.url("/").toString(), store.session.first().serverUrl)
    }

    @Test
    fun notReadyRediscoveryDoesNotDuplicateCandidate() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"not_ready"}""", code = 503))

        var emit: ((DiscoveredServer) -> Unit)? = null
        val api = LumenApi(server.url("/"), directOkHttpClient())
        val viewModel = ServerUrlViewModel(
            ApplicationProvider.getApplicationContext(),
            store,
            apiFor = { api },
            discoveryFactory = { _, onFound ->
                emit = onFound
                FakeDiscovery { onFound(DiscoveredServer("192.168.1.50", 8080)) }
            },
            io = Dispatchers.Main,
        )
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(1, viewModel.state.value.servers.size)
        assertEquals(false, viewModel.state.value.servers.single().ready)
        assertEquals(false, viewModel.state.value.servers.single().checking)

        // Second mDNS announcement for the same not-ready server must not create a duplicate key.
        emit!!.invoke(DiscoveredServer("192.168.1.50", 8080))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(1, viewModel.state.value.servers.size)
        // The HTTPS probe wins (the injected apiFor answers for any URL), so
        // the listed candidate is the https one.
        assertEquals("https://192.168.1.50:8080", viewModel.state.value.servers.single().url)
    }

    @Test
    fun unreachableCandidateCanBeRediscovered() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // First check fails healthz on both probes (https, then http) -> unreachable.
        server.enqueue(json("""{"status":"nope"}""", code = 500))
        server.enqueue(json("""{"status":"nope"}""", code = 500))

        var emit: ((DiscoveredServer) -> Unit)? = null
        val api = LumenApi(server.url("/"), directOkHttpClient())
        val viewModel = ServerUrlViewModel(
            ApplicationProvider.getApplicationContext(),
            store,
            apiFor = { api },
            discoveryFactory = { _, onFound ->
                emit = onFound
                FakeDiscovery { onFound(DiscoveredServer("192.168.1.50", 8080)) }
            },
            io = Dispatchers.Main,
        )
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue(viewModel.state.value.servers.isEmpty())

        // Server recovers and is rediscovered via mDNS.
        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"ready"}"""))
        emit!!.invoke(DiscoveredServer("192.168.1.50", 8080))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(1, viewModel.state.value.servers.size)
        assertTrue(viewModel.state.value.servers.single().ready)
    }

    @Test
    fun notReadyCandidateIsRecheckedByPoll() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"not_ready"}""", code = 503))

        val viewModel = vm()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(false, viewModel.state.value.servers.single().ready)

        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"ready"}"""))
        advanceTimeBy(com.lumen.tv.ui.NOT_READY_POLL_MS + 1)
        runCurrent()

        assertTrue(viewModel.state.value.servers.single().ready)
    }

    @Test
    fun rescanRechecksNotReadyServerWithoutDuplicating() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"not_ready"}""", code = 503))

        val viewModel = vm()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(false, viewModel.state.value.servers.single().ready)

        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"ready"}"""))
        viewModel.rescan()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(1, viewModel.state.value.servers.size)
        assertTrue(viewModel.state.value.servers.single().ready)
    }

    @Test
    fun manualConnectRejectsNotReadyServer() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"not_ready"}""", code = 503))
        var connected = false
        val viewModel = vm(onConnected = { connected = true })
        server.enqueue(json("""{"status":"ok"}"""))
        server.enqueue(json("""{"status":"not_ready"}""", code = 503))

        viewModel.connect("http://anything:1")
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(false, connected)
        assertEquals("", store.session.first().serverUrl)
        assertTrue(viewModel.state.value.error?.contains("not ready") == true)
    }

    /** Fires the discovery callback on start; the scan itself is faked. */
    private class FakeDiscovery(private val fire: () -> Unit) : LumenDiscovery {
        override fun start() = fire()

        override fun stop() = Unit
    }
}
