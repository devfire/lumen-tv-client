package com.lumen.tv.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lumen.tv.data.ApiErrorCode
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.MAX_PEEK_N
import com.lumen.tv.data.PeekEntry
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.isTransient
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

data class PhotoGridUiState(
    val entries: List<PeekEntry> = emptyList(),
    val total: Long? = null,
    val loading: Boolean = true,
    val reconnecting: Boolean = false,
    val error: String? = null,
    /** Every position is loaded; [requestMore] has nothing left to fetch. */
    val exhausted: Boolean = false,
)

private const val PAGE = MAX_PEEK_N
/** Smallest server bucket; Coil downsamples to the grid cell. */
private const val THUMB_SIZE = "720p"
/** Fetched up front: about two screens of the 4-column grid. */
private const val INITIAL_TARGET = 32

/**
 * Thumbnail grid for one album (or the whole library), paged through
 * `GET /v1/slideshow/peek` (server caps a page at [MAX_PEEK_N]).
 *
 * The server's order is the slideshow's deterministic order, so an
 * entry's `position` is exactly where the slideshow must start.
 * Pages load until [PhotoGridUiState.entries] reaches a target that
 * scrolling raises; images themselves load only for composed cells.
 */
class PhotoGridViewModel(
    private val api: LumenApi,
    private val sessionStore: SessionStore,
    private val albumId: Long? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onUnauthorized: () -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow(PhotoGridUiState())
    val state: StateFlow<PhotoGridUiState> = _state.asStateFlow()
    private var target = INITIAL_TARGET
    private var loader: Job? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        ensureLoaded()
    }

    fun retry() {
        _state.update { it.copy(error = null, loading = true) }
        ensureLoaded()
    }

    /** The grid scrolled near the last loaded entry: load more pages. */
    fun requestMore() {
        target += PAGE * 2
        ensureLoaded()
    }

    private fun ensureLoaded() {
        if (loader?.isActive == true) return
        loader = viewModelScope.launch { loadUntilTarget() }
    }

    private suspend fun loadUntilTarget() {
        var attempt = 0
        while (true) {
            val s = _state.value
            if (s.exhausted || s.entries.size >= target) {
                _state.update { it.copy(loading = false, reconnecting = false) }
                return
            }
            val from = s.entries.lastOrNull()?.position
            when (val res = withContext(io) { api.peek(from, PAGE, THUMB_SIZE, albumId) }) {
                is ApiResult.Ok -> {
                    attempt = 0
                    // `peek` wraps past the end, so a page can replay positions
                    // already shown (also when a sync changes the album mid-paging).
                    val last = from ?: -1
                    val fresh = res.value.items.filter { it.position > last }
                    val entries = s.entries + fresh
                    val exhausted = fresh.isEmpty() || entries.size >= res.value.total
                    _state.update {
                        it.copy(
                            entries = entries,
                            total = res.value.total,
                            exhausted = exhausted,
                            loading = false,
                            reconnecting = false,
                            error = null,
                        )
                    }
                }
                is ApiResult.Http -> {
                    if (res.code is ApiErrorCode.Unauthorized) {
                        signOut()
                        return
                    }
                    if (!res.isTransient()) {
                        _state.update { it.copy(loading = false, error = "Could not load photos") }
                        return
                    }
                    _state.update { it.copy(loading = false, reconnecting = true) }
                    delay(res.retryAfterSecs?.coerceAtLeast(1)?.times(1000) ?: reconnectDelayMs(attempt++))
                }
                is ApiResult.Network -> {
                    _state.update { it.copy(loading = false, reconnecting = true) }
                    delay(reconnectDelayMs(attempt++))
                }
            }
        }
    }

    private fun signOut() {
        viewModelScope.launch(io) { sessionStore.clearToken() }
        onUnauthorized()
    }

    companion object {
        fun factory(
            api: LumenApi,
            store: SessionStore,
            albumId: Long?,
            onUnauthorized: () -> Unit,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer { PhotoGridViewModel(api, store, albumId, onUnauthorized = onUnauthorized) }
        }
    }
}
