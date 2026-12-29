package com.lumen.tv.ui

import android.graphics.ImageDecoder
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil3.network.HttpException
import com.lumen.tv.data.AccountStatus
import com.lumen.tv.data.ApiErrorCode
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.MAX_PEEK_N
import com.lumen.tv.data.MeAccount
import com.lumen.tv.data.PeekEntry
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.Slide
import com.lumen.tv.data.accountStatus
import com.lumen.tv.data.isTransient
import com.lumen.tv.data.reconnectDelayMs
import com.lumen.tv.data.retryDelayMs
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

/** What to do about a media item that failed to load; shared by photos and videos. */
internal sealed interface MediaErrorAction {
    data object SignOut : MediaErrorAction

    /** Retry the same item, up to [MAX_ITEM_RETRIES] times (see [SlideshowViewModel.retryOrSkip]). */
    data object Retry : MediaErrorAction
    data class Skip(val notice: String, val relink: Boolean = false) : MediaErrorAction
}

private const val PHOTO_BROKEN = "Photo could not be shown — skipped"
private const val VIDEO_BROKEN = "Video could not be played — skipped"

/** 401 signs out; 408, 429 and 5xx retry; any other 4xx can never succeed, so it skips. */
internal fun classifyHttpStatus(status: Int, video: Boolean): MediaErrorAction {
    val media = if (video) "Video" else "Photo"
    return when (status) {
        401 -> MediaErrorAction.SignOut
        404 -> MediaErrorAction.Skip("$media unavailable — skipped")
        409 -> MediaErrorAction.Skip("Account needs relink — skipped", relink = true)
        413 -> MediaErrorAction.Skip("$media too large — skipped")
        408, 429 -> MediaErrorAction.Retry
        in 400..499 -> MediaErrorAction.Skip(if (video) VIDEO_BROKEN else PHOTO_BROKEN)
        else -> MediaErrorAction.Retry
    }
}

/**
 * Classifies a Media3 [PlaybackException]: HTTP statuses as [classifyHttpStatus];
 * IO/stall→retry (capped by [MAX_ITEM_RETRIES], like HTTP retries — a server that
 * always stalls on one video must not loop it forever); codec/container/other→skip.
 */
internal fun classifyVideoError(error: PlaybackException): MediaErrorAction {
    val http = generateSequence<Throwable>(error.cause) { it.cause }
        .take(8)
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
    if (http != null) return classifyHttpStatus(http.responseCode, video = true)
    val isIoOrStall = error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
        error.errorCode in 2000..2999 ||
        generateSequence<Throwable>(error.cause) { it.cause }.take(8).any { it is IOException }
    return if (isIoOrStall) {
        MediaErrorAction.Retry
    } else {
        MediaErrorAction.Skip(VIDEO_BROKEN)
    }
}

data class SlideshowUiState(
    val slide: Slide? = null,
    val loading: Boolean = true,
    val reconnecting: Boolean = false,
    val empty: Boolean = false,
    /** Why the server cannot be asked for slides; retrying by itself would not help. */
    val error: String? = null,
    val relinkBanner: Boolean = false,
    val notice: String? = null,
    val playing: Boolean = true,
    val sizeBucket: String = com.lumen.tv.data.DEFAULT_SIZE,
    /** Bump to make the screen load the current media again after a failure; a video retry resumes where it failed. */
    val imageRetryNonce: Int = 0,
    /** Bump to restart the current video from the beginning (replay, not a retry). */
    val videoReplayNonce: Int = 0,
)

/** Server caps peek at [MAX_PEEK_N]; the window keeps that many ahead. */
private const val WINDOW_AHEAD = MAX_PEEK_N
private const val WINDOW_BEHIND = 8
private const val WINDOW_MAX = WINDOW_AHEAD + WINDOW_BEHIND + 1
private const val FALLBACK_SIZE = "720p"
internal const val MAX_CONSECUTIVE_SKIPS = 5
private const val MAX_ITEM_RETRIES = 4
private const val NOTICE_MS = 5_000L

private fun List<MeAccount>.anyNeedsRelink() = any { it.accountStatus() == AccountStatus.NeedsRelink }

/**
 * Fullscreen slideshow: countdown starts when the image renders, network
 * loss never leaves the screen, quality demotion only on decode/memory
 * failure (never on HTTP errors) and only for this ViewModel's lifetime.
 *
 * [prefetch] is injected (Screen wires Coil): keeps this ViewModel
 * context-free and unit-testable. [cancelPrefetch] drops the Coil
 * prefetches whose positions left the window, so stale downloads cannot
 * starve the visible photo and API calls on the shared dispatcher.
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
    private val prefetch: (List<PeekEntry>) -> Unit = {},
    private val cancelPrefetch: (Set<Long>) -> Unit = { _ -> },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onUnauthorized: () -> Unit = {},
    /** False on render surfaces no wider than 1080p: a stored 4k bucket is capped, never requested. */
    private val canRender4k: Boolean = true,
) : ViewModel() {
    private val _state = MutableStateFlow(SlideshowUiState())
    val state: StateFlow<SlideshowUiState> = _state.asStateFlow()

    private var advanceJob: Job? = null
    private var fetchJob: Job? = null
    private var prefetchJob: Job? = null
    private var skipJob: Job? = null
    private var jumpJob: Job? = null
    /** Active while [SlideshowUiState.notice] is a passing one; the "paused" notice has no timer. */
    private var noticeJob: Job? = null

    /** Steps queued while a server jump is in flight; consumed as one landing jump, never per-press fetches. */
    private var pendingDelta = 0L
    /** True until [enter] resolves; steps pressed meanwhile are queued so they cannot replace the opening slide. */
    private var entering = true
    private var loadGen = 0
    private var failures = 0
    private var consecutiveSkips = 0
    private var itemRetries = 0
    private var imageRetried = false
    private var started = false
    private var signedOut = false
    private var videoEnded = false
    /** True until the current slide's image has rendered (or is given up on); no countdown before that. */
    private var awaitingRender = true
    private var currentIntervalSecs = 5

    /** Local slide window, keyed by position; guarded by its own lock (fills run on [io]). */
    private val window = LinkedHashMap<Long, Slide>()

    private fun windowKeys(): Set<Long> = synchronized(window) { window.keys.toSet() }

    /** Dispose prefetches for slides that are no longer in the window (all of them on sign-out/clear). */
    private fun cancelStalePrefetches() = cancelPrefetch(windowKeys())
    private var windowTotal: Long? = null
    private var windowBucket: String? = null

    /** A 4k bucket on a surface that renders at 1080p could only be downsampled; ask for 1080p instead. */
    private fun capBucket(bucket: String): String =
        if (!canRender4k && bucket == "4k") "1080p" else bucket

    fun start() {
        if (started) return
        started = true
        viewModelScope.launch {
            val session = withContext(io) { sessionStore.session.first() }
            currentIntervalSecs = session.intervalSecs.coerceIn(5, 120)
            _state.update {
                it.copy(sizeBucket = capBucket(session.sizeBucket), playing = true)
            }
            observeSettings()
            enter(session.position)
            entering = false
            // Queued presses step from the opening slide; without one there is nothing to step from.
            if (_state.value.slide == null) resetPendingNav() else if (pendingDelta != 0L) launchJump()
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
        if (_state.value.slide?.total == 1L) {
            // Every step lands on the slide already shown; a photo just stays.
            if (isCurrentSlideVideo()) replayVideo()
            return
        }
        if (tryLocalStep(delta)) {
            pendingDelta = 0 // Landed locally; any queued jump is moot.
            return
        }
        pendingDelta += delta
        // Both the initial load and a running jump loop consume pendingDelta when they get there.
        if (entering || jumpJob?.isActive == true) return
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
                    )
                    return@launch
                }
                val landing = (current.position + d).mod(current.total)
                if (landing == current.position) continue // Full-loop delta: already there.
                val beforeLanding = (landing - 1).mod(current.total)
                fetch(
                    apiCall = { api.slideNext(beforeLanding, _state.value.sizeBucket, albumId) },
                    gen = gen,
                )
                // Loop: consume any steps pressed while this fetch was in flight.
            }
        }
    }

    /** A new replay nonce makes the screen rebuild the player, which starts the current video over. */
    private fun replayVideo() {
        ++loadGen // A pending error retry would restart the replay.
        cancelInFlight()
        _state.update { it.copy(reconnecting = false, videoReplayNonce = it.videoReplayNonce + 1) }
    }

    private fun resetPendingNav() {
        pendingDelta = 0
    }

    fun togglePlay() {
        if (_state.value.playing) pause() else play()
    }

    /** Does nothing while playing, so a repeated Play cannot restart the countdown. */
    fun play() {
        if (_state.value.playing) return
        _state.update { it.copy(playing = true) }
        clearPausedNotice()
        consecutiveSkips = 0
        if (videoEnded && isCurrentSlideVideo()) {
            videoEnded = false
            next()
        } else {
            scheduleAdvance()
        }
    }

    fun pause() {
        _state.update { it.copy(playing = false) }
        advanceJob?.cancel()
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
        awaitingRender = false
        viewModelScope.launch(io) { sessionStore.setPosition(slide.position) }
        failures = 0
        consecutiveSkips = 0
        itemRetries = 0
        imageRetried = false
        clearPausedNotice()
        _state.update { it.copy(reconnecting = false, loading = false) }
        launchWindowFill(slide.position)
    }

    /** Coil `onError`: HTTP errors branch on status, I/O errors retry, the rest are decode failures. */
    fun onImageError(error: Throwable) {
        when {
            error is HttpException -> onImageHttpError(error.response.code)
            // ImageDecoder's DecodeException extends IOException, so it is tested first.
            Build.VERSION.SDK_INT >= 28 && error is ImageDecoder.DecodeException -> onImageDecodeFailure()
            error is IOException -> onMediaError(MediaErrorAction.Retry)
            else -> onImageDecodeFailure()
        }
    }

    /** Coil `onError` with an HTTP status (body unavailable to the loader). */
    fun onImageHttpError(status: Int) = onMediaError(classifyHttpStatus(status, video = false))

    /** ExoPlayer `onPlayerError`: photo error semantics without 720p demotion. */
    fun onVideoError(error: PlaybackException) = onMediaError(classifyVideoError(error))

    /** The slide has no URL the client will load, so nothing is ever going to render. */
    fun onSlideUnresolvable() = skipBroken(PHOTO_BROKEN)

    /** Decode/`OutOfMemoryError`: demote to 720p once, never on HTTP errors or videos. */
    fun onImageDecodeFailure() {
        if (isCurrentSlideVideo()) return
        if (_state.value.sizeBucket == FALLBACK_SIZE || imageRetried) {
            skipBroken(PHOTO_BROKEN)
            return
        }
        imageRetried = true
        _state.update { it.copy(sizeBucket = FALLBACK_SIZE) }
        showNotice("Reduced image quality to fit this TV")
        refetchCurrentAt(FALLBACK_SIZE)
    }

    /** Takes the relink banner down once `/v1/me` reports no account that needs it. */
    suspend fun refreshRelinkBanner() {
        val me = withContext(io) { api.me() } as? ApiResult.Ok ?: return
        if (!me.value.accounts.anyNeedsRelink()) _state.update { it.copy(relinkBanner = false) }
    }

    // --- internals ---

    private fun showNotice(text: String) {
        noticeJob?.cancel()
        _state.update { it.copy(notice = text) }
        noticeJob = viewModelScope.launch {
            delay(NOTICE_MS)
            _state.update { it.copy(notice = null) }
        }
    }

    /** The "paused" notice is stale once a slide renders or playback resumes. */
    private fun clearPausedNotice() {
        if (noticeJob?.isActive != true) _state.update { it.copy(notice = null) }
    }

    private fun observeSettings() {
        // Compared with the stored value, not the shown one, which a decode failure may have demoted.
        var storedBucket = _state.value.sizeBucket
        viewModelScope.launch {
            sessionStore.session
                .map { it.sizeBucket to it.intervalSecs.coerceIn(5, 120) }
                .distinctUntilChanged()
                .collect { (bucket, interval) ->
                    val effective = capBucket(bucket)
                    val sizeChanged = effective != storedBucket && effective != _state.value.sizeBucket
                    storedBucket = effective
                    val intervalChanged = interval != currentIntervalSecs
                    currentIntervalSecs = interval
                    if (sizeChanged) {
                        imageRetried = false
                        clearWindow() // Window image URLs are built at the old bucket.
                        _state.update { it.copy(sizeBucket = effective) }
                        if (_state.value.slide != null && !isCurrentSlideVideo()) {
                            refetchCurrentAt(effective)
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
                    _state.update { it.copy(relinkBanner = me.value.accounts.anyNeedsRelink()) }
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
                    )
                    return
                }
                else -> {
                    if (me is ApiResult.Http && me.code is ApiErrorCode.Unauthorized) {
                        signOut()
                        return
                    }
                    if (!me.isTransient()) {
                        showError(me)
                        return
                    }
                    _state.update { it.copy(reconnecting = true, loading = false) }
                    delay(retryDelayMs((me as? ApiResult.Http)?.retryAfterSecs, attempt++))
                }
            }
        }
    }

    private suspend fun fetch(apiCall: suspend () -> ApiResult<Slide>, gen: Int) {
        _state.update { it.copy(loading = it.slide == null) }
        var call = apiCall
        var restarted = false
        var attempt = 0
        while (gen == loadGen) {
            val res = withContext(io) { call() }
            if (gen != loadGen) return
            if (res is ApiResult.Ok) {
                failures = 0
                rememberSlide(res.value)
                _state.update {
                    it.copy(
                        slide = res.value,
                        loading = true, // Image still rendering; timer starts onSuccess.
                        reconnecting = false,
                        empty = res.value.total == 0L,
                        error = null,
                    )
                }
                return
            }
            if (res is ApiResult.Http && res.code is ApiErrorCode.Unauthorized) {
                signOut()
                return
            }
            if (res is ApiResult.Http && res.code is ApiErrorCode.NotFound) {
                if (restarted) {
                    // The server answers 404 for a library or album with nothing to show.
                    _state.update { it.copy(loading = false, reconnecting = false, empty = true, error = null) }
                    return
                }
                // Order shifts as syncs add/remove photos; restart once.
                restarted = true
                call = { api.slideNext(null, _state.value.sizeBucket, albumId) }
                continue
            }
            if (!res.isTransient()) {
                showError(res)
                return
            }
            _state.update { it.copy(reconnecting = true, loading = false) }
            delay(retryDelayMs((res as? ApiResult.Http)?.retryAfterSecs, attempt++))
        }
    }

    private fun showError(failure: ApiResult<*>) {
        val cause = if (failure is ApiResult.Http) {
            "the server returned HTTP ${failure.status}"
        } else {
            "unexpected response from the server"
        }
        _state.update {
            it.copy(loading = false, reconnecting = false, empty = false, error = "Could not load photos — $cause")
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
            it.copy(slide = slide, loading = true, reconnecting = false, empty = false, error = null)
        }
        return true
    }

    /** Call before [slide] replaces the current one in [_state]. */
    private fun rememberSlide(slide: Slide) {
        // The screen reloads only when the URL changes; an unchanged one stays rendered.
        if (slide.item.image_url != _state.value.slide?.item?.image_url) {
            awaitingRender = true
            advanceJob?.cancel()
        }
        itemRetries = 0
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
        cancelStalePrefetches()
        val bucket = _state.value.sizeBucket
        val gen = loadGen
        val total = _state.value.slide?.total ?: 0L
        if (total <= 1L) return
        prefetchJob = viewModelScope.launch(io) {
            // Peek only for neighbours the window does not already hold.
            if (windowMissing(position, total, bucket, dir = 1, count = minOf(WINDOW_AHEAD.toLong(), total - 1))) {
                when (val peek = api.peek(position, WINDOW_AHEAD, bucket, albumId)) {
                    is ApiResult.Ok -> if (gen == loadGen) {
                        addToWindow(peek.value.items, peek.value.total, bucket)
                        prefetch(peek.value.items)
                    }
                    else -> Unit // Swallowed: never blocks the current slide.
                }
            }
            if (gen != loadGen) return@launch
            val behindCount = minOf(WINDOW_BEHIND.toLong(), total - 1).toInt()
            if (!windowMissing(position, total, bucket, dir = -1, count = behindCount.toLong())) return@launch
            // peek(anchor) returns the entries after anchor, so anchoring
            // behindCount+1 back yields exactly the behindCount predecessors.
            val anchor = (position - behindCount.toLong() - 1L).mod(total)
            when (val peek = api.peek(anchor, behindCount, bucket, albumId)) {
                is ApiResult.Ok -> if (gen == loadGen) {
                    addToWindow(peek.value.items, peek.value.total, bucket)
                    prefetch(peek.value.items)
                }
                else -> Unit
            }
        }
    }

    /** True when the window has no usable entries or misses a neighbour of [position] in direction [dir]. */
    private fun windowMissing(position: Long, total: Long, bucket: String, dir: Long, count: Long): Boolean =
        synchronized(window) {
            windowBucket != bucket || (1..count).any { (position + dir * it).mod(total) !in window }
        }

    private fun isVideoSlide(slide: Slide?): Boolean =
        resolveVideoUrl(slide?.item, api) != null

    private fun isCurrentSlideVideo(): Boolean =
        isVideoSlide(_state.value.slide)

    private fun scheduleAdvance() {
        advanceJob?.cancel()
        if (awaitingRender) return // [onImageRendered] starts the countdown.
        if (jumpJob?.isActive == true) return // The slide is being replaced; its countdown must not override the jump.
        val slide = _state.value.slide ?: return
        if (slide.total == 0L || !_state.value.playing || isVideoSlide(slide)) return
        advanceJob = viewModelScope.launch {
            delay(currentIntervalSecs * 1000L)
            next() // Windowed: autoplay steps are usually local, like a manual FF.
        }
    }

    private fun onMediaError(action: MediaErrorAction) {
        when (action) {
            MediaErrorAction.SignOut -> signOut()
            MediaErrorAction.Retry -> retryOrSkip()
            is MediaErrorAction.Skip -> {
                if (action.relink) {
                    _state.update { it.copy(relinkBanner = true) }
                }
                skipBroken(action.notice)
            }
        }
    }

    /**
     * Retry up to [MAX_ITEM_RETRIES] times, then move on if there is another
     * item. A single-item slideshow has nowhere to move on to, so it pauses
     * instead of replaying the same broken item forever.
     */
    private fun retryOrSkip() {
        val total = _state.value.slide?.total ?: 0L
        if (itemRetries >= MAX_ITEM_RETRIES && total == 1L) {
            // The skip cap is min(MAX_CONSECUTIVE_SKIPS, total) = 1, so this pauses
            // (skipBroken replaces the notice with its paused one).
            val media = if (isCurrentSlideVideo()) "Video" else "Photo"
            skipBroken("$media failed to load — skipped", countTowardsPause = true)
        } else if (itemRetries >= MAX_ITEM_RETRIES && total > 1L) {
            val media = if (isCurrentSlideVideo()) "Video" else "Photo"
            // Never pauses: the retries already spaced the requests, and an outage must heal unattended.
            skipBroken("$media failed to load — skipped", countTowardsPause = false)
        } else {
            itemRetries++
            retrySameImage()
        }
    }

    /**
     * Transient media-load failure (5xx/IOException): keep the current slide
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
                    _state.update { it.copy(slide = res.value, loading = true, reconnecting = false, error = null) }
                }
                is ApiResult.Http -> {
                    if (res.code is ApiErrorCode.Unauthorized) signOut() else retrySameImage()
                }
                is ApiResult.Network, ApiResult.Malformed -> retrySameImage()
            }
        }
    }

    private fun skipBroken(notice: String, countTowardsPause: Boolean = true) {
        if (countTowardsPause) consecutiveSkips++
        val total = _state.value.slide?.total ?: 0L
        val cap = if (total > 0L) minOf(MAX_CONSECUTIVE_SKIPS.toLong(), total) else MAX_CONSECUTIVE_SKIPS.toLong()
        if (countTowardsPause && consecutiveSkips >= cap) {
            loadGen++
            cancelInFlight()
            awaitingRender = false // Nothing left to wait for: resuming counts down to the next slide.
            noticeJob?.cancel()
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
        showNotice(notice)
        val backoffMs = if (consecutiveSkips <= 1) 0L else reconnectDelayMs(consecutiveSkips - 2)
        skipJob = viewModelScope.launch {
            if (backoffMs > 0L) {
                delay(backoffMs)
                if (gen != loadGen) return@launch
            }
            fetch(
                apiCall = { api.slideNext(_state.value.slide?.position, _state.value.sizeBucket, albumId) },
                gen = gen,
            )
        }
    }

    private fun signOut() {
        if (signedOut) return
        signedOut = true
        loadGen++
        cancelInFlight()
        cancelPrefetch(emptySet())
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
        cancelStalePrefetches()
    }

    override fun onCleared() {
        cancelPrefetch(emptySet())
        super.onCleared()
    }

    companion object {
        fun factory(
            api: LumenApi,
            store: SessionStore,
            albumId: Long? = null,
            startPosition: Long? = null,
            prefetch: (List<PeekEntry>) -> Unit = {},
            cancelPrefetch: (Set<Long>) -> Unit = { _ -> },
            onUnauthorized: () -> Unit,
            canRender4k: Boolean = true,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SlideshowViewModel(
                    api,
                    store,
                    albumId,
                    startPosition,
                    prefetch,
                    cancelPrefetch,
                    onUnauthorized = onUnauthorized,
                    canRender4k = canRender4k,
                )
            }
        }
    }
}
