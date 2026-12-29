package com.lumen.tv.ui

import android.util.Log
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
import com.lumen.tv.data.MAX_RETRY_AFTER_SECS
import com.lumen.tv.data.clampRetryAfterSecs
import com.lumen.tv.data.isTransient
import com.lumen.tv.data.reconnectDelayMs
import java.net.URLEncoder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Jitter guard: poll `interval + 500 ms` after each response arrives. */
const val POLL_SLACK_MS = 500L

fun pollDelayMs(intervalSecs: Long, retryAfterSecs: Long? = null): Long =
    ((clampRetryAfterSecs(retryAfterSecs ?: intervalSecs) ?: 0L) * 1000) + POLL_SLACK_MS

fun formatCountdown(remainingSecs: Long): String {
    val s = remainingSecs.coerceAtLeast(0)
    return "%02d:%02d".format(s / 60, s % 60)
}

private fun resolveVerifyUrl(verifyUrl: String, serverUrl: String): HttpUrl? {
    val serverOrigin = LumenApi.normalizeBaseUrl(serverUrl) ?: return null
    val fallback = serverOrigin.newBuilder()
        .encodedPath("/pair")
        .query(null)
        .fragment(null)
        .build()

    val trimmed = verifyUrl.trim()
    val candidate: HttpUrl? = when {
        trimmed.isEmpty() -> null
        trimmed.startsWith("/") && !trimmed.startsWith("//") -> serverOrigin.resolve(trimmed)
        else -> trimmed.toHttpUrlOrNull()
    }

    return if (
        candidate != null &&
        candidate.host.equals(serverOrigin.host, ignoreCase = true) &&
        candidate.username.isEmpty() &&
        candidate.password.isEmpty()
    ) {
        if (serverOrigin.scheme == "https" && candidate.scheme == "http") {
            candidate.newBuilder()
                .scheme("https")
                .port(serverOrigin.port)
                .build()
        } else {
            candidate
        }
    } else {
        fallback
    }
}

/**
 * Human-readable approval URL for desktop/laptop browsers (without `?code=`),
 * validated against [serverUrl]'s host and scheme.
 */
fun verifyDisplayUrl(verifyUrl: String, serverUrl: String): String =
    resolveVerifyUrl(verifyUrl, serverUrl)?.toString()
        ?: "${serverUrl.trimEnd('/')}/pair"

/**
 * Approval target for the QR code.
 *
 * Validates that any absolute `verifyUrl` matches [serverUrl]'s host (falling
 * back to `<serverUrl>/pair` otherwise), preserves `https://` when [serverUrl]
 * uses HTTPS, and URL-encodes [userCode].
 */
fun approvalUrl(verifyUrl: String, serverUrl: String, userCode: String): String {
    val safeBase = resolveVerifyUrl(verifyUrl, serverUrl)
        ?: return "${serverUrl.trimEnd('/')}/pair?code=${URLEncoder.encode(userCode, "UTF-8")}"
    return safeBase.newBuilder()
        .setQueryParameter("code", userCode)
        .build()
        .toString()
}

data class PairingState(
    val userCode: String = "",
    /** Human-readable approval URL (e.g. `http://192.168.1.50:8080/pair`) for desktop/laptop browsers. */
    val verifyUrl: String = "",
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
        _state.update {
            it.copy(
                loading = true,
                statusMessage = null,
                retryCountdownSecs = null,
                reconnecting = false,
            )
        }
        pollJob = viewModelScope.launch {
            when (val res = withContext(io) { api.startPair() }) {
                is ApiResult.Ok -> {
                    val start = res.value
                    _state.update {
                        it.copy(
                            loading = false,
                            userCode = start.user_code,
                            verifyUrl = verifyDisplayUrl(start.verify_url, serverUrl),
                            qrContent = approvalUrl(start.verify_url, serverUrl, start.user_code),
                            expiresInSecs = start.expires_in,
                            reconnecting = false,
                        )
                    }
                    startTicker(start.expires_in)
                    runPollLoop(start.device_code, start.interval)
                }
                is ApiResult.Http, ApiResult.Malformed -> {
                    if (res is ApiResult.Http && res.code is ApiErrorCode.RateLimited) {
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
                            reconnecting = false,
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
        var failures = 0
        // Transient failures keep the code: retry with backoff until it expires.
        suspend fun backOff() {
            _state.update { it.copy(reconnecting = true, statusMessage = null) }
            delay(maxOf(pollDelayMs(interval), reconnectDelayMs(failures++)))
        }
        while (true) {
            if (failures > 0 && _state.value.expiresInSecs <= 0) {
                return fail("Code expired — get a new code", terminal = true)
            }
            val res = pollAndPersist(deviceCode) ?: return fail(
                "Could not save the pairing. Remove this TV in the admin page, then get a new code.",
                terminal = true,
            )
            when (res) {
                is ApiResult.Ok -> when (val poll = res.value) {
                    is PairPoll.Pending -> {
                        failures = 0
                        interval = poll.interval.coerceAtLeast(1)
                        _state.update { it.copy(reconnecting = false, statusMessage = null) }
                        delay(pollDelayMs(interval))
                    }
                    is PairPoll.Approved -> {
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
                    else -> if (res.isTransient()) {
                        backOff()
                    } else {
                        return fail("Pairing failed. Get a new code.", terminal = true)
                    }
                }
                // Bounded by the code's expiry. An unreadable approval is followed by
                // NotFound, which tells the user how to clean up.
                is ApiResult.Network, ApiResult.Malformed -> backOff()
            }
        }
    }

    /**
     * One poll, with an approval persisted before it returns. Uncancellable:
     * the server deletes the pairing row when it hands out the token, so a
     * discarded response or interrupted write orphans the device.
     * Returns `null` if the token could not be saved.
     */
    private suspend fun pollAndPersist(deviceCode: String): ApiResult<PairPoll>? =
        withContext(NonCancellable + io) {
            val res = api.pollPair(deviceCode)
            val poll = (res as? ApiResult.Ok)?.value
            if (poll is PairPoll.Approved) {
                try {
                    sessionStore.setPairing(poll.device_token, poll.device_id, poll.device_name)
                } catch (e: Exception) {
                    // Keystore and DataStore failures share no narrower supertype.
                    Log.w("PairingViewModel", "Failed to save pairing", e)
                    return@withContext null
                }
            }
            res
        }

    private fun fail(message: String, terminal: Boolean) {
        pollJob?.cancel()
        if (terminal) tickerJob?.cancel()
        _state.update { it.copy(statusMessage = message, reconnecting = false) }
    }

    private suspend fun countdownThenRetry(retryAfterSecs: Long) {
        var remaining = retryAfterSecs.coerceIn(1L, MAX_RETRY_AFTER_SECS)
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
