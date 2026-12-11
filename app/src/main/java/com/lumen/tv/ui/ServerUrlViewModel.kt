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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    init {
        startDiscovery()
    }

    fun onManualUrlChange(value: String) {
        _state.update { it.copy(manualUrl = value, error = null) }
    }

    fun connect(url: String) {
        val api = apiFor(url.trim())
        if (api == null) {
            _state.update { it.copy(error = "Enter a valid http:// or https:// address, e.g. http://192.168.1.50:8080") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(connecting = true, error = null) }
            val ok = withContext(io) { validate(api) }
            if (ok == null) {
                _state.update { it.copy(connecting = false, error = "Server not reachable") }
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
        if (!seen.add(url)) return
        _state.update { it.copy(servers = it.servers + ServerCandidate(url, ready = false, checking = true)) }
        viewModelScope.launch {
            val ready = withContext(io) {
                val api = apiFor(url) ?: return@withContext null
                validate(api)
            }
            markChecked(url, ready)
        }
    }

    private fun markChecked(url: String, ready: Boolean?) {
        _state.update { s ->
            if (ready == null) {
                // Unreachable: drop the candidate, allow rediscovery.
                s.copy(servers = s.servers.filterNot { it.url == url })
            } else {
                s.copy(
                    servers = s.servers.map {
                        if (it.url == url) it.copy(ready = ready, checking = false) else it
                    },
                )
            }
        }
        if (ready == null) seen.remove(url)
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
}
