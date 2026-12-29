package com.lumen.tv.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lumen.tv.data.Album
import com.lumen.tv.data.ApiErrorCode
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.isTransient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AlbumPickerUiState(
    val albums: List<Album> = emptyList(),
    val loading: Boolean = true,
    val reconnecting: Boolean = false,
    val error: String? = null,
    val sort: AlbumSort = AlbumSort.Title,
)

/** Album picker order; persisted by name in [com.lumen.tv.data.Session]. */
enum class AlbumSort(val label: String) {
    Title("Title A–Z"),
    CreatedAsc("Oldest first"),
    CreatedDesc("Newest first"),
    ;

    fun next(): AlbumSort = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromWire(value: String?): AlbumSort = entries.firstOrNull { it.name == value } ?: Title
    }
}

/** Untitled albums last, then title, then id: mirrors the server's title order. */
private val albumTitleComparator: Comparator<Album> =
    compareBy<Album> { it.title.isNullOrBlank() }
        .thenBy { it.title }
        .thenBy { it.id }

/**
 * Order [albums] for the picker. Date orders sort by [Album.created_at]
 * (when the server first saw the album), then by [Album.id]: the server
 * assigns ids in first-seen order, so id breaks the ties a bulk first
 * sync creates (many albums sharing one millisecond, or `0` from a
 * server predating the field) in true first-seen order instead of
 * collapsing the date orders onto the title order.
 */
fun sortAlbums(albums: List<Album>, sort: AlbumSort): List<Album> = when (sort) {
    AlbumSort.Title -> albums.sortedWith(albumTitleComparator)
    AlbumSort.CreatedAsc -> albums.sortedWith(
        compareBy<Album> { it.created_at }.thenBy { it.id },
    )
    AlbumSort.CreatedDesc -> albums.sortedWith(
        compareByDescending<Album> { it.created_at }.thenByDescending { it.id },
    )
}

/** Front screen after pairing: pick an album (or the whole library) to play. */
class AlbumPickerViewModel(
    private val api: LumenApi,
    private val sessionStore: SessionStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onUnauthorized: () -> Unit = {},
    private val onPicked: (Long?, String) -> Unit = { _, _ -> },
) : ViewModel() {
    private val _state = MutableStateFlow(AlbumPickerUiState())
    val state: StateFlow<AlbumPickerUiState> = _state.asStateFlow()
    private var started = false

    fun start() {
        if (started) return
        started = true
        load()
    }

    fun retry() = load()

    /** Advance Title → Oldest → Newest → Title and persist the choice. */
    fun cycleSort() {
        val next = _state.value.sort.next()
        _state.update { it.copy(sort = next) }
        viewModelScope.launch { withContext(io) { sessionStore.setAlbumSort(next.name) } }
    }

    fun pick(albumId: Long?, title: String) {
        viewModelScope.launch {
            withContext(io) { sessionStore.setAlbumId(albumId) }
            onPicked(albumId, title)
        }
    }

    private fun load() {
        viewModelScope.launch {
            val persisted = withContext(io) { sessionStore.session.first() }
            _state.update { it.copy(sort = AlbumSort.fromWire(persisted.albumSort)) }
            var attempt = 0
            while (true) {
                when (val res = withContext(io) { api.albums() }) {
                    is ApiResult.Ok -> {
                        _state.update {
                            it.copy(albums = res.value.albums, loading = false, reconnecting = false, error = null)
                        }
                        return@launch
                    }
                    is ApiResult.Http -> {
                        if (res.code is ApiErrorCode.Unauthorized) {
                            withContext(io) { sessionStore.clearToken() }
                            onUnauthorized()
                            return@launch
                        }
                        if (!res.isTransient()) {
                            _state.update { it.copy(loading = false, error = "Could not load albums") }
                            return@launch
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
    }

    companion object {
        fun factory(
            api: LumenApi,
            store: SessionStore,
            onUnauthorized: () -> Unit,
            onPicked: (Long?, String) -> Unit,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer { AlbumPickerViewModel(api, store, onUnauthorized = onUnauthorized, onPicked = onPicked) }
        }
    }
}
