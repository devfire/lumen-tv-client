package com.lumen.tv.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lumen.tv.data.AccountStatus
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.MAX_PEEK_N
import com.lumen.tv.data.PeekEntry
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.Slide
import com.lumen.tv.data.accountStatus
import com.lumen.tv.data.isTransient
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Action for a Media3 [PlaybackException] on a video slide. */
internal sealed interface VideoErrorAction {
    data object SignOut : VideoErrorAction
    data object Retry : VideoErrorAction
    data class Skip(val notice: String, val relink: Boolean = false) : VideoErrorAction
}

/**
 * Classifies Media3 [PlaybackException] with photo error parity, without
 * quality demotion: HTTP status maps 401→sign-out, 404/413→skip,
 * 409→relink+skip, else retry; IO/stall→retry; codec/container/other→skip.
 */
internal fun classifyVideoError(error: PlaybackException): VideoErrorAction {
    val http = generateSequence<Throwable>(error.cause) { it.cause }
        .take(8)
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
    if (http != null) {
        return when (http.responseCode) {
            401 -> VideoErrorAction.SignOut
            404 -> VideoErrorAction.Skip("Video unavailable — skipped")
            409 -> VideoErrorAction.Skip("Account needs relink — skipped", relink = true)
            413 -> VideoErrorAction.Skip("Video too large — skipped")
            else -> VideoErrorAction.Retry
        }
    }
    val isIoOrStall = error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
        error.errorCode in 2000..2999 ||
        generateSequence<Throwable>(error.cause) { it.cause }.take(8).any { it is IOException }
    return if (isIoOrStall) {
        VideoErrorAction.Retry
    } else {
        VideoErrorAction.Skip("Video could not be played — skipped")
    }
}

/** Capped reconnect backoff: 5 → 10 → 20 → 60 s, reset on success. */
fun reconnectDelayMs(attempt: Int): Long = when {
    attempt <= 0 -> 5_000L
    attempt == 1 -> 10_000L
    attempt == 2 -> 20_000L
    else -> 60_000L
}

data class SlideshowUiState(
    val slide: Slide? = null,
    val loading: Boolean = true,
    val reconnecting: Boolean = false,
    val empty: Boolean = false,
    val relinkBanner: Boolean = false,
    val notice: String? = null,
    val playing: Boolean = true,
    val sizeBucket: String = com.lumen.tv.data.DEFAULT_SIZE,
    /** Bump to make the screen re-request the same image after a transient load failure. */
    val imageRetryNonce: Int = 0,
)

/** Server caps peek at [MAX_PEEK_N]; the window keeps that many ahead. */
private const val WINDOW_AHEAD = MAX_PEEK_N
private const val WINDOW_BEHIND = 8
private const val WINDOW_MAX = WINDOW_AHEAD + WINDOW_BEHIND + 1
private const val FALLBACK_SIZE = "720p"
internal const val MAX_CONSECUTIVE_SKIPS = 5

/**
 * Fullscreen slideshow: countdown starts when the image renders, transient
 * loss never leaves the screen, quality demotion only on decode/memory
 * failure (never on HTTP errors).
 *
 * [prefetch] is injected (Screen wires Coil): keeps this ViewModel
 * context-free and unit-testable.
 *
 * Navigation is windowed: peeked/visited slides are kept in a small
 * position-keyed window (bounded by [WINDOW_MAX], tagged with the size
 * bucket and total they were fetched at). [next]/[prev] resolve inside
 * the window with no API call; only a step outside it hits the server.
 */
class SlideshowViewModel(
    private val api: LumenApi,
    private val sessionStore: SessionStore,
    private val albumId: Long? = null,
    /** When set, open on this slideshow position instead of the stored resume point. */
    private val startPosition: Long? = null,
    private val prefetch: (List<PeekEntry>, String) -> Unit = { _, _ -> },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onUnauthorized: () -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow(SlideshowUiState())
    val state: StateFlow<SlideshowUiState> = _state.asStateFlow()

    private var advanceJob: Job? = null
    private var fetchJob: Job? = null
    private var prefetchJob: Job? = null
    private var skipJob: Job? = null
    private var jumpJob: Job? = null

    /** Steps queued while a server jump is in flight; consumed as one landing jump, never per-press fetches. */
    private var pendingDelta = 0L
    private var loadGen = 0
    private var failures = 0
    private var consecutiveSkips = 0
    private var imageRetried = false
    private var started = false
    private var signedOut = false
    private var videoEnded = false
    private var currentIntervalSecs = 5

    /** Local slide window, keyed by position; guarded by its own lock (fills run on [io]). */
    private val window = LinkedHashMap<Long, Slide>()
    private var windowTotal: Long? = null
    private var windowBucket: String? = null

    fun start() {
        if (started) return
        started = true
        viewModelScope.launch {
            val session = withContext(io) { sessionStore.session.first() }
            currentIntervalSecs = session.intervalSecs.coerceIn(5, 120)
            _state.update {
                it.copy(sizeBucket = session.sizeBucket, playing = true)
            }
            observeSettings()
            enter(session.position)
        }
    }

    fun next() {
        consecutiveSkips = 0
        step(1)
    }

    fun prev() {
        consecutiveSkips = 0
        step(-1)
    }

    /**
     * One navigation step: local window first (instant). On a window miss,
     * steps coalesce — presses arriving while a jump fetch is in flight
     * accumulate in [pendingDelta] and the jump loop lands once on the
     * final position instead of fetching every intermediate slide.
     */
    private fun step(delta: Long) {
        if (tryLocalStep(delta)) {
            pendingDelta = 0 // Landed locally; any queued jump is moot.
            return
        }
        pendingDelta += delta
        if (jumpJob?.isActive == true) return // The running jump loop consumes pendingDelta.
        launchJump()
    }

    /**
     * Fetch the landing slide for the accumulated [pendingDelta] in one
     * call (`slideNext` aimed one before the landing position, the same
     * trick as resume), then keep consuming steps queued while it flew.
     */
    private fun launchJump() {
        val gen = ++loadGen
        cancelInFlight()
        jumpJob = viewModelScope.launch {
            while (gen == loadGen) {
                val d = pendingDelta
                pendingDelta = 0
                if (d == 0L) return@launch
                val current = _state.value.slide
                if (current == null || current.total <= 0L) {
                    fetch(
                        apiCall = {
                            if (d < 0) api.slidePrev(null, _state.value.sizeBucket, albumId)
                            else api.slideNext(null, _state.value.sizeBucket, albumId)
                        },
                        gen = gen,
                        allowRefetch = true,
                    )
                    return@launch
                }
                val landing = (current.position + d).mod(current.total)
                if (landing == current.position) continue // Full-loop delta: already there.
                val beforeLanding = (landing - 1).mod(current.total)
                fetch(
                    apiCall = { api.slideNext(beforeLanding, _state.value.sizeBucket, albumId) },
                    gen = gen,
                    allowRefetch = true,
                )
                // Loop: consume any steps pressed while this fetch was in flight.
            }
        }
    }

    private fun resetPendingNav() {
        pendingDelta = 0
    }

    fun togglePlay() {
        val playing = !_state.value.playing
        _state.update { it.copy(playing = playing) }
        if (playing) {
            consecutiveSkips = 0
            if (videoEnded && isCurrentSlideVideo()) {
                videoEnded = false
                next()
            } else {
                scheduleAdvance()
            }
        } else {
            advanceJob?.cancel()
        }
    }

    /** Coil `onSuccess`: persist, warm the TV-local cache, start countdown. */
    fun onImageRendered() {
        val slide = _state.value.slide ?: return
        markSlideReady(slide)
        scheduleAdvance()
    }

    /** ExoPlayer `STATE_READY`: persist and prefetch without starting a photo timer. */
    fun onVideoReady() {
        val slide = _state.value.slide ?: return
        videoEnded = false
        markSlideReady(slide)
    }

    /** ExoPlayer `STATE_ENDED`: advance via [next] when playing; defer until resume if paused. */
    fun onVideoEnded() {
        val slide = _state.value.slide ?: return
        if (slide.total == 0L) return
        if (_state.value.playing) {
            videoEnded = false
            next()
        } else {
            videoEnded = true
        }
    }

    private fun markSlideReady(slide: Slide) {
        viewModelScope.launch(io) { sessionStore.setPosition(slide.position) }
        failures = 0
        consecutiveSkips = 0
        imageRetried = false
        _state.update { it.copy(reconnecting = false, loading = false) }
        launchWindowFill(slide.position)
    }

    /** Coil `onError` with an HTTP status (body unavailable to the loader). */
    fun onImageHttpError(status: Int) {
        when (status) {
            401 -> signOut()
            404 -> skipBroken("Photo unavailable — skipped")
            409 -> { // Only /v1/media/{id}/image emits needs_relink.
                _state.update { it.copy(relinkBanner = true) }
                skipBroken("Account needs relink — skipped")
            }
            else -> retrySameImage()
        }
    }

    /** ExoPlayer `onPlayerError`: mirror photo error semantics without 720p demotion. */
    fun onVideoError(error: PlaybackException) {
        when (val action = classifyVideoError(error)) {
            VideoErrorAction.SignOut -> signOut()
            VideoErrorAction.Retry -> retrySameImage()
            is VideoErrorAction.Skip -> {
                if (action.relink) {
                    _state.update { it.copy(relinkBanner = true) }
                }
                skipBroken(action.notice)
            }
        }
    }

    /** Coil `onError` with a non-HTTP failure (offline, timeout): retry the same image. */
    fun onImageNetworkError() = retrySameImage()

    /** Decode/`OutOfMemoryError`: demote to 720p once, never on HTTP errors or videos. */
    fun onImageDecodeFailure() {
        if (isCurrentSlideVideo()) return
        if (_state.value.sizeBucket == FALLBACK_SIZE || imageRetried) {
            skipBroken("Photo could not be shown — skipped")
            return
        }
        imageRetried = true
        _state.update {
            it.copy(
                sizeBucket = FALLBACK_SIZE,
                notice = "Reduced image quality to fit this TV",
            )
        }
        viewModelScope.launch(io) { sessionStore.setSizeBucket(FALLBACK_SIZE) }
        refetchCurrentAt(FALLBACK_SIZE)
    }

    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    // --- internals ---

    private fun observeSettings() {
        viewModelScope.launch {
            sessionStore.session
                .map { it.sizeBucket to it.intervalSecs.coerceIn(5, 120) }
                .distinctUntilChanged()
                .collect { (bucket, interval) ->
                    val sizeChanged = bucket != _state.value.sizeBucket
                    val intervalChanged = interval != currentIntervalSecs
                    currentIntervalSecs = interval
                    if (sizeChanged) {
                        imageRetried = false
                        clearWindow() // Window image URLs are built at the old bucket.
                        _state.update { it.copy(sizeBucket = bucket) }
                        if (_state.value.slide != null && !isCurrentSlideVideo()) {
                            refetchCurrentAt(bucket)
                        }
                    } else if (intervalChanged && advanceJob?.isActive == true && !isCurrentSlideVideo()) {
                        scheduleAdvance()
                    }
                }
        }
    }

    private suspend fun enter(storedPosition: Long?) {
        var attempt = 0
        while (true) {
            when (val me = withContext(io) { api.me() }) {
                is ApiResult.Ok -> {
                    if (me.value.item_count == 0L && albumId == null) {
                        _state.update { it.copy(loading = false, empty = true) }
                        return
                    }
                    _state.update {
                        it.copy(
                            relinkBanner = me.value.accounts.any { a ->
                                a.accountStatus() == AccountStatus.NeedsRelink
                            },
                        )
                    }
                    // `next` returns the slide after `position`, so aim one back;
                    // null (or 0) starts from the first photo.
                    val resumeFrom = when {
                        startPosition != null -> if (startPosition == 0L) null else startPosition - 1
                        storedPosition == null || storedPosition == 0L -> null
                        else -> storedPosition - 1
                    }
                    fetch(
                        apiCall = { api.slideNext(resumeFrom, _state.value.sizeBucket, albumId) },
                        gen = ++loadGen,
                        allowRefetch = true,
                    )
                    return
                }
                is ApiResult.Http -> {
                    if (me.code is com.lumen.tv.data.ApiErrorCode.Unauthorized) {
                        signOut()
                        return
                    }
                    if (!me.isTransient()) {
                        _state.update { it.copy(loading = false, empty = true) }
                        return
                    }
                    _state.update { it.copy(reconnecting = true, loading = false) }
                    delay(retryAfterOrBackoff(me.retryAfterSecs, attempt++))
                }
                is ApiResult.Network -> {
                    _state.update { it.copy(reconnecting = true, loading = false) }
                    delay(retryAfterOrBackoff(null, attempt++))
                }
            }
        }
    }

    private suspend fun fetch(
        apiCall: suspend () -> ApiResult<Slide>,
        gen: Int,
        allowRefetch: Boolean,
    ) {
        _state.update { it.copy(loading = it.slide == null) }
        var attempt = 0
        var refetchLeft = if (allowRefetch) 1 else 0
        while (gen == loadGen) {
            when (val res = withContext(io) { apiCall() }) {
                is ApiResult.Ok -> {
                    if (gen != loadGen) return
                    failures = 0
                    rememberSlide(res.value)
                    _state.update {
                        it.copy(
                            slide = res.value,
                            loading = true, // Image still rendering; timer starts onSuccess.
                            reconnecting = false,
                            empty = res.value.total == 0L,
                        )
                    }
                    return
                }
                is ApiResult.Http -> {
                    if (res.code is com.lumen.tv.data.ApiErrorCode.Unauthorized) {
                        signOut()
                        return
                    }
                    if (res.code is com.lumen.tv.data.ApiErrorCode.NotFound && refetchLeft > 0) {
                        refetchLeft--
                        // Order shifts as syncs add/remove photos; restart once.
                        when (val retry = withContext(io) { api.slideNext(null, _state.value.sizeBucket, albumId) }) {
                            is ApiResult.Ok -> {
                                if (gen != loadGen) return
                                failures = 0
                                rememberSlide(retry.value)
                                _state.update {
                                    it.copy(slide = retry.value, loading = true, reconnecting = false)
                                }
                                return
                            }
                            // A transient refetch failure is not an empty library:
                            // fall through to the reconnect loop below.
                            is ApiResult.Network -> {
                                _state.update { it.copy(reconnecting = true, loading = false) }
                                delay(retryAfterOrBackoff(null, attempt++))
                                continue
                            }
                            is ApiResult.Http -> {
                                if (retry.code is com.lumen.tv.data.ApiErrorCode.Unauthorized) {
                                    signOut()
                                    return
                                }
                                if (retry.isTransient() || retry.code is com.lumen.tv.data.ApiErrorCode.RateLimited) {
                                    _state.update { it.copy(reconnecting = true, loading = false) }
                                    delay(retryAfterOrBackoff(retry.retryAfterSecs, attempt++))
                                    continue
                                }
                                _state.update { it.copy(loading = false, empty = true) }
                                return
                            }
                        }
                    }
                    if (res.code is com.lumen.tv.data.ApiErrorCode.RateLimited) {
                        _state.update { it.copy(reconnecting = true, loading = false) }
                        delay((res.retryAfterSecs ?: 5).coerceAtLeast(1) * 1000)
                    } else if (!res.isTransient()) {
                        _state.update { it.copy(loading = false, empty = true) }
                        return
                    } else {
                        _state.update { it.copy(reconnecting = true, loading = false) }
                        delay(retryAfterOrBackoff(res.retryAfterSecs, attempt++))
                    }
                }
                is ApiResult.Network -> {
                    _state.update { it.copy(reconnecting = true, loading = false) }
                    delay(retryAfterOrBackoff(null, attempt++))
                }
            }
        }
    }

    /**
     * Resolve a step of [delta] (±1, wrapping) from the local window.
     * Returns false when the target is not windowed (or the window was
     * fetched at another bucket/total), leaving the caller to ask the server.
     */
    private fun tryLocalStep(delta: Long): Boolean {
        val current = _state.value.slide ?: return false
        if (current.total <= 0L) return false
        val target = (current.position + delta).mod(current.total)
        val slide = synchronized(window) {
            if (windowBucket != _state.value.sizeBucket) null else window[target]?.takeIf { it.total == current.total }
        } ?: return false
        ++loadGen // Invalidate any in-flight server fetch/peek for the old slide.
        cancelInFlight()
        failures = 0
        rememberSlide(slide)
        _state.update {
            it.copy(slide = slide, loading = true, reconnecting = false, empty = false)
        }
        return true
    }

    private fun rememberSlide(slide: Slide) {
        val bucket = _state.value.sizeBucket
        synchronized(window) {
            if (windowBucket != bucket || windowTotal != slide.total) {
                window.clear()
                windowBucket = bucket
                windowTotal = slide.total
            }
            window[slide.position] = slide
            trimWindowLocked(slide.position)
        }
    }

    private fun addToWindow(entries: List<PeekEntry>, total: Long, bucket: String) {
        synchronized(window) {
            if (windowBucket != bucket || windowTotal != total) {
                window.clear()
                windowBucket = bucket
                windowTotal = total
            }
            entries.forEach { window[it.position] = Slide(it.position, total, it.item) }
            _state.value.slide?.let { trimWindowLocked(it.position) }
        }
    }

    private fun clearWindow() {
        synchronized(window) {
            window.clear()
            windowTotal = null
            windowBucket = null
        }
    }

    /** Keep the [WINDOW_MAX] slides closest (circularly) to [center]. Caller holds the window lock. */
    private fun trimWindowLocked(center: Long) {
        val total = windowTotal ?: return
        if (total <= 0L || window.size <= WINDOW_MAX) return
        val keep = window.keys
            .sortedBy { pos -> minOf((pos - center).mod(total), (center - pos).mod(total)) }
            .take(WINDOW_MAX)
            .toSet()
        window.keys.retainAll(keep)
    }

    /**
     * Top up the window around [position]: peek [WINDOW_AHEAD] forward,
     * and — only when a predecessor is missing — seed behind via one
     * wrapped peek anchored [WINDOW_BEHIND] back. Peeked slides are also
     * handed to Coil via [prefetch]; failures are swallowed, a window
     * miss just falls back to the server on the next step.
     */
    private fun launchWindowFill(position: Long) {
        prefetchJob?.cancel()
        val bucket = _state.value.sizeBucket
        val gen = loadGen
        val total = _state.value.slide?.total ?: 0L
        prefetchJob = viewModelScope.launch(io) {
            when (val peek = api.peek(position, WINDOW_AHEAD, bucket, albumId)) {
                is ApiResult.Ok -> if (gen == loadGen) {
                    addToWindow(peek.value.items, peek.value.total, bucket)
                    prefetch(peek.value.items, bucket)
                }
                else -> Unit // Swallowed: never blocks the current slide.
            }
            if (gen != loadGen || total <= 1L) return@launch
            val behindCount = minOf(WINDOW_BEHIND.toLong(), total - 1).toInt()
            val missingBehind = synchronized(window) {
                (1..behindCount).any { (position - it.toLong()).mod(total) !in window }
            }
            if (!missingBehind) return@launch
            // peek(anchor) returns the entries after anchor, so anchoring
            // behindCount+1 back yields exactly the behindCount predecessors.
            val anchor = (position - behindCount.toLong() - 1L).mod(total)
            when (val peek = api.peek(anchor, behindCount, bucket, albumId)) {
                is ApiResult.Ok -> if (gen == loadGen) {
                    addToWindow(peek.value.items, peek.value.total, bucket)
                    prefetch(peek.value.items, bucket)
                }
                else -> Unit
            }
        }
    }

    private fun isVideoSlide(slide: Slide?): Boolean =
        resolveVideoUrl(slide?.item, api) != null

    private fun isCurrentSlideVideo(): Boolean =
        isVideoSlide(_state.value.slide)

    private fun scheduleAdvance() {
        advanceJob?.cancel()
        val slide = _state.value.slide ?: return
        if (slide.total == 0L || !_state.value.playing || isVideoSlide(slide)) return
        advanceJob = viewModelScope.launch {
            delay(currentIntervalSecs * 1000L)
            next() // Windowed: autoplay steps are usually local, like a manual FF.
        }
    }

    /**
     * Transient image-load failure (5xx/IOException): keep the current slide
     * and re-request the *same* image with capped backoff — bumping
     * [SlideshowUiState.imageRetryNonce] makes the screen load it again (see
     * [PhotoSlide]). Never advances, never demotes quality.
     */
    private fun retrySameImage() {
        val gen = ++loadGen
        cancelInFlight()
        resetPendingNav()
        _state.update { it.copy(reconnecting = true) }
        viewModelScope.launch {
            delay(reconnectDelayMs(failures))
            if (gen != loadGen) return@launch
            failures++
            _state.update { it.copy(imageRetryNonce = it.imageRetryNonce + 1) }
        }
    }

    /**
     * Re-fetch the *current* slide at [size] after a decode failure: `prev`
     * with `position + 1` wraps back onto the same entry, and the server
     * rebuilds its `image_url` at the new bucket.
     */
    private fun refetchCurrentAt(size: String) {
        val slide = _state.value.slide ?: return
        val gen = ++loadGen
        cancelInFlight()
        resetPendingNav()
        fetchJob = viewModelScope.launch {
            val beforeCurrent = if (slide.total > 0) (slide.position + 1) % slide.total else slide.position
            when (val res = withContext(io) { api.slidePrev(beforeCurrent, size, albumId) }) {
                is ApiResult.Ok -> {
                    if (gen != loadGen) return@launch
                    failures = 0
                    rememberSlide(res.value)
                    _state.update { it.copy(slide = res.value, loading = true, reconnecting = false) }
                }
                is ApiResult.Http -> {
                    if (res.code is com.lumen.tv.data.ApiErrorCode.Unauthorized) signOut() else retrySameImage()
                }
                is ApiResult.Network -> retrySameImage()
            }
        }
    }

    private fun skipBroken(notice: String) {
        consecutiveSkips++
        val total = _state.value.slide?.total ?: 0L
        val cap = if (total > 0L) minOf(MAX_CONSECUTIVE_SKIPS.toLong(), total) else MAX_CONSECUTIVE_SKIPS.toLong()
        if (consecutiveSkips >= cap) {
            loadGen++
            cancelInFlight()
            val pausedNotice = if (_state.value.relinkBanner) {
                "Unable to load photos — slideshow paused. Relink account in server admin"
            } else {
                "Unable to load photos — slideshow paused"
            }
            _state.update {
                it.copy(
                    playing = false,
                    loading = false,
                    reconnecting = false,
                    notice = pausedNotice,
                )
            }
            return
        }
        val gen = ++loadGen
        cancelInFlight()
        resetPendingNav()
        clearWindow() // A broken slide may mean the order shifted; re-window from the server slide.
        _state.update { it.copy(notice = notice) }
        val backoffMs = if (consecutiveSkips <= 1) 0L else reconnectDelayMs(consecutiveSkips - 2)
        skipJob = viewModelScope.launch {
            if (backoffMs > 0L) {
                delay(backoffMs)
                if (gen != loadGen) return@launch
            }
            fetch(
                apiCall = { api.slideNext(_state.value.slide?.position, _state.value.sizeBucket, albumId) },
                gen = gen,
                allowRefetch = true,
            )
        }
    }

    private fun signOut() {
        if (signedOut) return
        signedOut = true
        loadGen++
        cancelInFlight()
        resetPendingNav()
        viewModelScope.launch {
            withContext(io) { sessionStore.clearToken() }
            onUnauthorized()
        }
    }

    private fun cancelInFlight() {
        videoEnded = false
        advanceJob?.cancel()
        fetchJob?.cancel()
        prefetchJob?.cancel()
        skipJob?.cancel()
        jumpJob?.cancel()
    }

    private fun retryAfterOrBackoff(retryAfterSecs: Long?, attempt: Int): Long =
        if (retryAfterSecs != null) retryAfterSecs.coerceAtLeast(1) * 1000
        else reconnectDelayMs(attempt)

    companion object {
        fun factory(
            api: LumenApi,
            store: SessionStore,
            albumId: Long? = null,
            startPosition: Long? = null,
            prefetch: (List<PeekEntry>, String) -> Unit = { _, _ -> },
            onUnauthorized: () -> Unit,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SlideshowViewModel(api, store, albumId, startPosition, prefetch, onUnauthorized = onUnauthorized)
            }
        }
    }
}
