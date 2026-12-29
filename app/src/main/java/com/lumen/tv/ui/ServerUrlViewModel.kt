package com.lumen.tv.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lumen.tv.LumenApp
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import com.lumen.tv.discovery.DiscoveredServer
import com.lumen.tv.discovery.LumenDiscovery
import com.lumen.tv.discovery.LumenNsdDiscovery
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How often a listed-but-not-ready server is re-checked until it reports ready. */
const val NOT_READY_POLL_MS = 5_000L

data class ServerCandidate(
    val url: String,
    val ready: Boolean,
    val checking: Boolean = false,
)

data class ServerUrlState(
    val servers: List<ServerCandidate> = emptyList(),
    val manualUrl: String = "",
    val connecting: Boolean = false,
    val scanned: Boolean = false,
    val error: String? = null,
)

/** Discovery-first setup with manual fallback; persists only validated URLs. */
class ServerUrlViewModel(
    appContext: Context,
    private val sessionStore: SessionStore,
    private val apiFor: (String) -> LumenApi?,
    private val discoveryFactory: ((Context, (DiscoveredServer) -> Unit) -> LumenDiscovery)? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onConnected: () -> Unit = {},
) : ViewModel() {
    private val context = appContext.applicationContext
    private val _state = MutableStateFlow(ServerUrlState())
    val state: StateFlow<ServerUrlState> = _state.asStateFlow()

    private var discovery: LumenDiscovery? = null
    private var scanJob: Job? = null
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private var pollJob: Job? = null

    /**
     * Poll `/readyz` while a listed server is not ready. The loop stops as
     * soon as nothing is waiting to be re-checked; [markChecked] restarts it
     * when a check leaves a server not ready, so an idle list costs no timer.
     */
    private fun ensurePolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                delay(NOT_READY_POLL_MS)
                recheckNotReady()
                if (_state.value.servers.none { !it.ready && !it.checking }) return@launch
            }
        }
    }

    init {
        startDiscovery()
    }

    /** Restart discovery (e.g. "Change server" returns here) and re-check not-ready servers now. */
    fun rescan() {
        scanJob?.cancel()
        discovery?.stop()
        seen.clear()
        _state.update { it.copy(scanned = false) }
        startDiscovery()
        recheckNotReady()
    }

    fun onManualUrlChange(value: String) {
        _state.update { it.copy(manualUrl = value, error = null) }
    }

    fun connect(url: String) {
        val api = apiFor(url.trim())
        if (api == null) {
            _state.update { it.copy(error = LumenApi.serverAddressError(url)) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(connecting = true, error = null) }
            val ok = withContext(io) { validate(api) }
            if (ok == null) {
                _state.update { it.copy(connecting = false, error = "Server not reachable") }
                return@launch
            }
            if (!ok) {
                // Same readiness rule as the discovered list: a not-ready
                // server is not connectable, typed in or discovered.
                _state.update { it.copy(connecting = false, error = "Server not ready yet — try again shortly") }
                return@launch
            }
            sessionStore.setServerUrl(api.baseUrl.toString())
            // Keep any token: it is only valid on the server that minted it,
            // and a stale one is cleared by the 401 path in the slideshow.
            _state.update { it.copy(connecting = false) }
            onConnected()
        }
    }

    private fun startDiscovery() {
        val factory = discoveryFactory
            ?: { ctx: Context, onFound: (DiscoveredServer) -> Unit ->
                LumenNsdDiscovery(ctx, viewModelScope, onFound)
            }
        val d = factory(context, ::onDiscovered)
        discovery = d
        d.start()
        scanJob = viewModelScope.launch {
            delay(com.lumen.tv.discovery.SCAN_TIMEOUT_MS)
            _state.update { it.copy(scanned = true) }
        }
    }

    private fun onDiscovered(found: DiscoveredServer) {
        val url = found.url
        // Already listed (e.g. re-announced after a rescan): poll/rescan re-checks it.
        // Match scheme variants too: discovery always announces HTTP, but the
        // listed candidate may be the HTTPS URL the probe settled on.
        if (_state.value.servers.any { sameServer(it.url, url) }) return
        if (!seen.add(url)) return
        checkCandidate(url)
    }

    /** Same host:port, ignoring scheme (discovery announces HTTP; probes may upgrade to HTTPS). */
    private fun sameServer(a: String, b: String): Boolean =
        a == b || a.substringAfter("://") == b.substringAfter("://")

    private fun checkCandidate(url: String) {
        _state.update { s ->
            if (s.servers.any { it.url == url }) {
                s.copy(servers = s.servers.map { if (it.url == url) it.copy(checking = true) else it })
            } else {
                s.copy(servers = s.servers + ServerCandidate(url, ready = false, checking = true))
            }
        }
        viewModelScope.launch {
            val (chosen, ready) = withContext(io) { probeCandidate(url) }
            markChecked(url, chosen, ready)
        }
    }

    /**
     * Validate a discovered candidate, trying HTTPS before plaintext HTTP
     * (mDNS advertises no scheme). A TLS failure (e.g. an HTTP-only server
     * answering a ClientHello) falls through to HTTP; the listed URL is then
     * the HTTP one, so the UI can warn that the connection is unencrypted.
     * Returns the URL that answered (or [url]) and its readiness (null when
     * no probe answered).
     */
    private suspend fun probeCandidate(url: String): Pair<String, Boolean?> {
        for (probe in ServerValidation.probeUrls(url)) {
            val api = apiFor(probe) ?: continue
            val ready = validate(api) ?: continue
            return probe to ready
        }
        return url to null
    }

    /** Re-validate listed-but-not-ready servers that are not already being checked. */
    private fun recheckNotReady() {
        _state.value.servers.filter { !it.ready && !it.checking }.map { it.url }.forEach(::checkCandidate)
    }

    private fun markChecked(url: String, chosen: String, ready: Boolean?) {
        _state.update { s ->
            if (ready == null) {
                // Unreachable: drop the candidate, allow rediscovery.
                s.copy(servers = s.servers.filterNot { it.url == url })
            } else {
                // Relabel to the URL that actually answered (https when the
                // probe won); distinctBy drops a duplicate if that URL is
                // already listed.
                s.copy(
                    servers = s.servers.map {
                        if (it.url == url) it.copy(url = chosen, ready = ready, checking = false) else it
                    }.distinctBy { it.url },
                )
            }
        }
        if (ready == null) seen.remove(url)
        if (ready == false) ensurePolling()
    }

    /**
     * `healthz` 200 `{"status":"ok"}` required; `readyz` 200 → ready,
     * 503 → listed but greyed. Null when unusable.
     */
    private suspend fun validate(api: LumenApi): Boolean? {
        val health = api.health()
        if (health !is ApiResult.Ok) return null
        return when (val ready = api.ready()) {
            is ApiResult.Ok -> ready.value
            else -> null
        }
    }

    override fun onCleared() {
        scanJob?.cancel()
        pollJob?.cancel()
        discovery?.stop()
    }

    companion object {
        fun factory(app: LumenApp, onConnected: () -> Unit): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val apiFor: (String) -> LumenApi? = { raw ->
                    LumenApi.normalizeBaseUrl(raw)?.let { LumenApi(it, app.sharedHttp.client) }
                }
                ServerUrlViewModel(app, app.sessionStore, apiFor, onConnected = onConnected)
            }
        }
    }
}



/** Test seam: pure candidate bookkeeping without Android NSD. */
object ServerValidation {
    fun candidateUrl(host: String, port: Int): String = LumenApi.candidateUrl(host, port)

    fun acceptsHealth(code: Int, body: String): Boolean = LumenApi.isHealthyResponse(code, body)

    /**
     * URLs to try, in order, for a discovered [url]: HTTPS first, then the
     * plaintext URL as discovered. An HTTPS URL is probed only as itself, so
     * a server already proven to speak TLS is never downgraded to HTTP.
     */
    fun probeUrls(url: String): List<String> =
        if (url.startsWith("http://", ignoreCase = true)) {
            listOf("https://" + url.substringAfter("://"), url)
        } else {
            listOf(url)
        }
}
