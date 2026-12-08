package com.lumen.tv.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lumen.tv.data.ApiErrorCode
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.PairPoll
import com.lumen.tv.data.SessionStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Jitter guard: poll `interval + 500 ms` after each response arrives. */
const val POLL_SLACK_MS = 500L

fun pollDelayMs(intervalSecs: Long, retryAfterSecs: Long? = null): Long =
    ((retryAfterSecs ?: intervalSecs).coerceAtLeast(0) * 1000) + POLL_SLACK_MS

fun formatCountdown(remainingSecs: Long): String {
    val s = remainingSecs.coerceAtLeast(0)
    return "%02d:%02d".format(s / 60, s % 60)
}

/** Approval target for the QR code; `/pair` fallback resolves against the server. */
fun approvalUrl(verifyUrl: String, serverUrl: String, userCode: String): String {
    val base = if (verifyUrl.startsWith("/")) serverUrl.trimEnd('/') + verifyUrl else verifyUrl
    return "$base?code=$userCode"
}

data class PairingState(
    val userCode: String = "",
    /** Full URL encoded in the QR (`verify_url + ?code=`; admin prefills from it). */
    val qrContent: String = "",
    val expiresInSecs: Long = 0,
    val statusMessage: String? = null,
    val reconnecting: Boolean = false,
    val retryCountdownSecs: Long? = null,
    val loading: Boolean = true,
)

sealed interface PairingEvent {
    data object Approved : PairingEvent
}

/**
 * Device-code flow honoring server rate limits: polls are scheduled
 * `interval + 500 ms` after the previous response arrives (the server
 * enforces the minimum gap between request arrivals, so polling exactly on
 * the interval trips 429 under jitter).
 */
class PairingViewModel(
    private val api: LumenApi,
    private val sessionStore: SessionStore,
    private val serverUrl: String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onApproved: () -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow(PairingState())
    val state: StateFlow<PairingState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<PairingEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<PairingEvent> = _events.asSharedFlow()

    private var pollJob: Job? = null
    private var tickerJob: Job? = null

    init {
        startPairing()
    }

    /** New code after expiry/lock/interruption; never auto-retries startPair. */
    fun getNewCode() {
        pollJob?.cancel()
        tickerJob?.cancel()
        startPairing()
    }

    private fun startPairing() {
        _state.update { it.copy(loading = true, statusMessage = null, retryCountdownSecs = null) }
        pollJob = viewModelScope.launch {
            when (val res = withContext(io) { api.startPair() }) {
                is ApiResult.Ok -> {
                    val start = res.value
                    _state.update {
                        it.copy(
                            loading = false,
                            userCode = start.user_code,
                            qrContent = approvalUrl(start.verify_url, serverUrl, start.user_code),
                            expiresInSecs = start.expires_in,
                        )
                    }
                    startTicker(start.expires_in)
                    runPollLoop(start.device_code, start.interval)
                }
                is ApiResult.Http -> {
                    if (res.code is ApiErrorCode.RateLimited) {
                        countdownThenRetry(res.retryAfterSecs ?: 60)
                    } else {
                        _state.update {
                            it.copy(loading = false, statusMessage = "Could not start pairing. Try again.")
                        }
                    }
                }
                is ApiResult.Network -> {
                    _state.update {
                        it.copy(
                            loading = false,
                            statusMessage = "No connection. Check the server address.",
                            reconnecting = true,
                        )
                    }
                }
            }
        }
    }

    private fun startTicker(expiresIn: Long) {
        tickerJob?.cancel()
        tickerJob = viewModelScope.launch {
            var remaining = expiresIn
            while (remaining >= 0) {
                _state.update { it.copy(expiresInSecs = remaining) }
                delay(1000)
                remaining--
            }
        }
    }

    private suspend fun runPollLoop(deviceCode: String, initialInterval: Long) {
        var interval = initialInterval.coerceAtLeast(1)
        while (true) {
            val res = withContext(io) { api.pollPair(deviceCode) }
            when (res) {
                is ApiResult.Ok -> when (val poll = res.value) {
                    is PairPoll.Pending -> {
                        interval = poll.interval.coerceAtLeast(1)
                        _state.update { it.copy(reconnecting = false, statusMessage = null) }
                        delay(pollDelayMs(interval))
                    }
                    is PairPoll.Approved -> {
                        // Persist before navigating: the token is one-shot.
                        sessionStore.setPairing(poll.device_token, poll.device_id, poll.device_name)
                        _events.emit(PairingEvent.Approved)
                        onApproved()
                        return
                    }
                }
                is ApiResult.Http -> when (res.code) {
                    ApiErrorCode.PairingExpired, ApiErrorCode.PairingLocked ->
                        return fail("Code expired or locked — get a new code", terminal = true)
                    ApiErrorCode.NotFound ->
                        return fail(
                            "Pairing interrupted or expired — get a new code; " +
                                "if this TV shows as paired in the admin page, remove it there.",
                            terminal = true,
                        )
                    ApiErrorCode.RateLimited -> {
                        delay(pollDelayMs(interval, res.retryAfterSecs ?: 60))
                    }
                    else -> return fail("Pairing failed. Get a new code.", terminal = true)
                }
                is ApiResult.Network -> {
                    _state.update { it.copy(reconnecting = true, statusMessage = "Reconnecting…") }
                    delay(pollDelayMs(interval))
                }
            }
        }
    }

    private fun fail(message: String, terminal: Boolean) {
        pollJob?.cancel()
        if (terminal) tickerJob?.cancel()
        _state.update { it.copy(statusMessage = message, reconnecting = false) }
    }

    private suspend fun countdownThenRetry(retryAfterSecs: Long) {
        var remaining = retryAfterSecs.coerceAtLeast(1)
        while (remaining > 0) {
            _state.update { it.copy(loading = false, retryCountdownSecs = remaining) }
            delay(1000)
            remaining--
        }
        _state.update { it.copy(retryCountdownSecs = null) }
        startPairing()
    }

    companion object {
        fun factory(
            api: LumenApi,
            store: SessionStore,
            serverUrl: String,
            onApproved: () -> Unit,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                PairingViewModel(api, store, serverUrl, onApproved = onApproved)
            }
        }
    }
}
