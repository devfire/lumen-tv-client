package com.lumen.tv.ui

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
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

/** 4k is offered only when the panel reports a ≥3840-wide physical mode. */
fun supports4k(physicalWidthPx: Int): Boolean = physicalWidthPx >= 3840

fun physicalWidthPx(context: Context): Int {
    val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    val display = manager?.getDisplay(Display.DEFAULT_DISPLAY)
    return display?.mode?.physicalWidth ?: 0
}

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
            _state.update {
                it.copy(
                    serverUrl = s.serverUrl,
                    intervalSecs = s.intervalSecs,
                    sizeBucket = s.sizeBucket,
                    canOffer4k = supports4k(physicalWidthPx(app)),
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
            _state.update { it.copy(error = "Enter a valid http:// or https:// address") }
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
                sessionStore.setServerUrl(api.baseUrl.toString())
                sessionStore.setIntervalSecs(_state.value.intervalSecs)
                sessionStore.setSizeBucket(_state.value.sizeBucket)
                _state.update { it.copy(saving = false) }
                onSignedOut()
                return@launch
            }

            if (!isSameOrigin) {
                // Do not transmit the existing bearer token to an unconfirmed new host.
                _state.update { it.copy(saving = false, pendingMigrationUrl = api.baseUrl.toString()) }
                return@launch
            }

            val result = withContext(io) {
                when (val me = api.me()) {
                    is ApiResult.Ok -> null
                    is ApiResult.Http ->
                        if (me.code is ApiErrorCode.Unauthorized) "UNAUTHORIZED"
                        else "Server rejected the request"
                    else -> "Server rejected the request"
                }
            }
            when (result) {
                null -> {
                    sessionStore.setServerUrl(api.baseUrl.toString())
                    sessionStore.setIntervalSecs(_state.value.intervalSecs)
                    sessionStore.setSizeBucket(_state.value.sizeBucket)
                    _state.update { it.copy(saving = false) }
                }
                "UNAUTHORIZED" -> {
                    sessionStore.setServerUrl(api.baseUrl.toString())
                    sessionStore.clearToken()
                    _state.update { it.copy(saving = false) }
                    onSignedOut()
                }
                else -> _state.update { it.copy(saving = false, error = result) }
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
            _state.update { it.copy(pendingMigrationUrl = null, error = "Enter a valid http:// or https:// address") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(saving = true, error = null) }
            val result = withContext(io) {
                when (val me = api.me()) {
                    is ApiResult.Ok -> null
                    is ApiResult.Http ->
                        if (me.code is ApiErrorCode.Unauthorized) "UNAUTHORIZED"
                        else "Server rejected the request"
                    else -> "Server rejected the request"
                }
            }
            when (result) {
                null -> {
                    sessionStore.setServerUrl(api.baseUrl.toString())
                    sessionStore.setIntervalSecs(_state.value.intervalSecs)
                    sessionStore.setSizeBucket(_state.value.sizeBucket)
                    _state.update { it.copy(saving = false, pendingMigrationUrl = null) }
                }
                "UNAUTHORIZED" -> {
                    sessionStore.setServerUrl(api.baseUrl.toString())
                    sessionStore.clearToken()
                    _state.update { it.copy(saving = false, pendingMigrationUrl = null) }
                    onSignedOut()
                }
                else -> _state.update {
                    it.copy(saving = false, pendingMigrationUrl = null, error = result)
                }
            }
        }
    }

    /** Switch to the new server without ever sending the old bearer token to it. */
    fun switchServerAndRepair() {
        val pendingUrl = _state.value.pendingMigrationUrl ?: return
        viewModelScope.launch {
            _state.update { it.copy(saving = true, error = null) }
            sessionStore.setServerUrl(pendingUrl)
            sessionStore.setIntervalSecs(_state.value.intervalSecs)
            sessionStore.setSizeBucket(_state.value.sizeBucket)
            sessionStore.clearToken()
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
            _state.update { it.copy(saving = true) }
            withContext(io) {
                sessionStore.setIntervalSecs(_state.value.intervalSecs)
                sessionStore.setSizeBucket(_state.value.sizeBucket)
            }
            _state.update { it.copy(saving = false) }
            onSaved()
        }
    }

    fun signOut() {
        viewModelScope.launch {
            sessionStore.clearToken()
            onSignedOut()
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
