package com.lumen.tv.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lumen.tv.LumenApp
import com.lumen.tv.data.ApiErrorCode
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.DEFAULT_SIZE
import com.lumen.tv.data.HttpClient
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 4k is offered only when the render surface is wider than 1080p. The panel's
 * physical mode is not the render resolution: most Android TVs (Shield
 * included) render the UI at 1920×1080 on a 4K panel, so a 4k download would
 * be downsampled by Coil back to 1080p with no visible gain.
 */
fun supports4k(renderWidthPx: Int): Boolean = renderWidthPx > 1920

/** Width of the window the slideshow actually renders to (the UI surface). */
fun renderWidthPx(context: Context): Int = context.resources.displayMetrics.widthPixels

data class SettingsState(
    val serverUrl: String = "",
    val intervalSecs: Int = 5,
    val sizeBucket: String = DEFAULT_SIZE,
    val saving: Boolean = false,
    val error: String? = null,
    val canOffer4k: Boolean = false,
    /**
     * Non-null when the user edited the server URL to a different origin than the
     * paired server: waits for explicit confirmation before sending the existing
     * bearer token to the new host (DHCP IP change) or clearing it to re-pair.
     */
    val pendingMigrationUrl: String? = null,
)

/**
 * Minimal settings: server URL (re-validated; token only sent to a new origin after
 * explicit migration confirmation), advance interval, size bucket, sign out.
 */
class SettingsViewModel(
    private val app: LumenApp,
    private val sessionStore: SessionStore = app.sessionStore,
    private val apiFor: (String) -> LumenApi? = { raw ->
        LumenApi.normalizeBaseUrl(raw)?.let { LumenApi(it, app.sharedHttp.client) }
    },
    private val migrationApiFor: (String) -> LumenApi? = { raw ->
        LumenApi.normalizeBaseUrl(raw)?.let { LumenApi(it, app.sharedHttp.clientForOrigin(it)) }
    },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onSignedOut: () -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow(SettingsState())
    val state: StateFlow<SettingsState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val s = withContext(io) { sessionStore.session.first() }
            val canOffer4k = supports4k(renderWidthPx(app))
            _state.update {
                it.copy(
                    serverUrl = s.serverUrl,
                    intervalSecs = s.intervalSecs,
                    // A 4k bucket persisted while the surface could render it
                    // must not come back on a 1080p surface.
                    sizeBucket = if (!canOffer4k && s.sizeBucket == "4k") "1080p" else s.sizeBucket,
                    canOffer4k = canOffer4k,
                )
            }
        }
    }

    fun onUrlChange(value: String) {
        _state.update { it.copy(serverUrl = value, error = null, pendingMigrationUrl = null) }
    }

    fun stepInterval(delta: Int) {
        _state.update { it.copy(intervalSecs = (it.intervalSecs + delta).coerceIn(5, 120)) }
    }

    fun selectSize(bucket: String) {
        if (bucket == "4k" && !_state.value.canOffer4k) return
        _state.update { it.copy(sizeBucket = bucket) }
    }

    fun save() {
        val url = _state.value.serverUrl.trim()
        val api = apiFor(url)
        if (api == null) {
            _state.update { it.copy(error = LumenApi.serverAddressError(url)) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(saving = true, error = null, pendingMigrationUrl = null) }
            val session = withContext(io) { sessionStore.session.first() }
            val currentOrigin = sessionStore.cachedServerOrigin
                ?: LumenApi.normalizeBaseUrl(session.serverUrl)
            val isSameOrigin = currentOrigin != null && HttpClient.sameOrigin(api.baseUrl, currentOrigin)
            val hasToken = sessionStore.cachedToken != null || session.deviceToken != null

            val health = withContext(io) { api.health() }
            if (health !is ApiResult.Ok) {
                _state.update { it.copy(saving = false, error = "Server not reachable") }
                return@launch
            }

            if (!hasToken) {
                applySettings(api.baseUrl.toString())
                _state.update { it.copy(saving = false) }
                onSignedOut()
                return@launch
            }

            if (!isSameOrigin) {
                // Do not transmit the existing bearer token to an unconfirmed new host.
                _state.update { it.copy(saving = false, pendingMigrationUrl = api.baseUrl.toString()) }
                return@launch
            }

            val result = withContext(io) { probe(api) }
            finishSave(result, api.baseUrl.toString(), clearPendingMigration = false)
        }
    }

    /** Outcome of probing `/v1/me`: success, revoked token, refusal, or no connection. */
    private sealed interface ProbeResult {
        data object Ok : ProbeResult
        data object Unauthorized : ProbeResult
        data class Rejected(val message: String) : ProbeResult
        data object Unreachable : ProbeResult
    }

    private suspend fun probe(api: LumenApi): ProbeResult = when (val me = api.me()) {
        is ApiResult.Ok -> ProbeResult.Ok
        is ApiResult.Http ->
            if (me.code is ApiErrorCode.Unauthorized) ProbeResult.Unauthorized
            else ProbeResult.Rejected("Server rejected the request")
        is ApiResult.Network -> ProbeResult.Unreachable
        ApiResult.Malformed -> ProbeResult.Rejected("Server rejected the request")
    }

    /** Persist the edited settings (and optionally clear the token) in one store edit. */
    private suspend fun applySettings(serverUrl: String, clearToken: Boolean = false) {
        sessionStore.saveSettings(
            serverUrl = serverUrl,
            intervalSecs = _state.value.intervalSecs,
            sizeBucket = _state.value.sizeBucket,
            clearToken = clearToken,
        )
    }

    private suspend fun finishSave(
        result: ProbeResult,
        serverUrl: String,
        clearPendingMigration: Boolean,
    ) {
        val pendingMigrationUrl = if (clearPendingMigration) null else _state.value.pendingMigrationUrl
        when (result) {
            ProbeResult.Ok -> {
                applySettings(serverUrl)
                _state.update { it.copy(saving = false, pendingMigrationUrl = pendingMigrationUrl) }
            }
            ProbeResult.Unauthorized -> {
                applySettings(serverUrl, clearToken = true)
                _state.update { it.copy(saving = false, pendingMigrationUrl = pendingMigrationUrl) }
                onSignedOut()
            }
            is ProbeResult.Rejected ->
                _state.update {
                    it.copy(saving = false, pendingMigrationUrl = pendingMigrationUrl, error = result.message)
                }
            ProbeResult.Unreachable ->
                _state.update {
                    it.copy(saving = false, pendingMigrationUrl = pendingMigrationUrl, error = "Server not reachable")
                }
        }
    }

    /**
     * User explicitly confirmed the new address is the same Lumen server (e.g. DHCP IP
     * change): probe `/v1/me` with a client scoped strictly to the confirmed origin.
     */
    fun confirmMigrateToken() {
        val pendingUrl = _state.value.pendingMigrationUrl ?: return
        val api = migrationApiFor(pendingUrl)
        if (api == null) {
            _state.update { it.copy(pendingMigrationUrl = null, error = LumenApi.serverAddressError(pendingUrl)) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(saving = true, error = null) }
            val result = withContext(io) { probe(api) }
            finishSave(result, api.baseUrl.toString(), clearPendingMigration = true)
        }
    }

    /** Switch to the new server without ever sending the old bearer token to it. */
    fun switchServerAndRepair() {
        val pendingUrl = _state.value.pendingMigrationUrl ?: return
        viewModelScope.launch {
            _state.update { it.copy(saving = true, error = null) }
            revokeBestEffort()
            applySettings(pendingUrl, clearToken = true)
            _state.update { it.copy(saving = false, pendingMigrationUrl = null) }
            onSignedOut()
        }
    }

    fun cancelMigration() {
        _state.update { it.copy(pendingMigrationUrl = null) }
    }

    fun savePrefsOnly(onSaved: () -> Unit = {}) {
        if (_state.value.saving) return
        viewModelScope.launch {
            val session = withContext(io) { sessionStore.session.first() }
            val edited = LumenApi.normalizeBaseUrl(_state.value.serverUrl.trim())
            val persisted = LumenApi.normalizeBaseUrl(session.serverUrl)
            if (edited != persisted) {
                // Never silently discard an edited server URL on Done.
                _state.update {
                    it.copy(error = "Server address changed — press Save to apply it before Done")
                }
                return@launch
            }
            _state.update { it.copy(saving = true) }
            withContext(io) { applySettings(session.serverUrl) }
            _state.update { it.copy(saving = false) }
            onSaved()
        }
    }

    fun signOut() {
        viewModelScope.launch {
            revokeBestEffort()
            sessionStore.clearToken()
            onSignedOut()
        }
    }

    /**
     * Best-effort self-revoke on the paired server (`DELETE /v1/me`) while the
     * token is still cached: clearing only the local copy would leave the
     * bearer token valid server-side. Any failure (old server without the
     * endpoint, offline) is ignored — the local token is still cleared.
     */
    private suspend fun revokeBestEffort() {
        val serverUrl = withContext(io) { sessionStore.session.first().serverUrl }
        if (serverUrl.isNotEmpty()) {
            withContext(io) { apiFor(serverUrl)?.deleteMe() }
        }
    }

    companion object {
        fun factory(app: LumenApp, onSignedOut: () -> Unit): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    SettingsViewModel(app, onSignedOut = onSignedOut)
                }
            }
    }
}
