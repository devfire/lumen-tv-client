package com.lumen.tv.ui

import android.view.KeyEvent as AndroidKeyEvent
import androidx.annotation.OptIn
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.SingletonImageLoader
import com.lumen.tv.LumenApp
import com.lumen.tv.data.ImageRequests
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.MediaKind
import com.lumen.tv.data.PeekEntry
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.SlideItem
import com.lumen.tv.data.captureTime
import com.lumen.tv.data.mediaKind
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.delay

/** How often to ask whether the account behind the relink banner has been relinked. */
private const val RELINK_CHECK_MS = 60_000L

/** TVs crop ~5% at the edges (overscan); 48dp keeps overlays in the safe area. */
private val OverscanPadding = 48.dp

internal enum class CenterKeyAction {
    None,
    TogglePlay,
    OpenSettings,
}

/** Result of [CenterKeyTracker.onKeyUp]: whether the key-up was consumed, plus the action. */
internal data class CenterKeyUp(val consumed: Boolean, val action: CenterKeyAction)

/**
 * Distinguishes short press (toggle play on key-up) from long press (open
 * settings on first repeat / long-press flag) without firing togglePlay on the
 * initial ACTION_DOWN or acting on orphan ACTION_UP events from a previous screen.
 */
internal class CenterKeyTracker {
    private var down = false
    private var longPressFired = false

    fun onKeyDown(repeatCount: Int, isLongPress: Boolean): CenterKeyAction {
        if (repeatCount == 0 && !isLongPress) {
            down = true
            longPressFired = false
            return CenterKeyAction.None
        }
        if (down && !longPressFired) {
            longPressFired = true
            return CenterKeyAction.OpenSettings
        }
        return CenterKeyAction.None
    }

    fun onKeyUp(isCanceled: Boolean): CenterKeyUp {
        val wasDown = down
        val wasLongPress = longPressFired
        down = false
        longPressFired = false
        if (!wasDown) return CenterKeyUp(false, CenterKeyAction.None)
        val action = if (!wasLongPress && !isCanceled) CenterKeyAction.TogglePlay else CenterKeyAction.None
        return CenterKeyUp(true, action)
    }

    fun reset() {
        down = false
        longPressFired = false
    }
}

internal fun resolveVideoUrl(item: SlideItem?, api: LumenApi): String? =
    item?.takeIf { it.mediaKind() == MediaKind.Video }
        ?.video_url
        ?.let { api.resolve(it) }

/**
 * Resolves the Coil prefetch URLs for peeked slides.
 *
 * Invariant: only poster/photo `image_url` is ever prefetched, for any `kind`.
 * Server video streams are `Cache-Control: private, no-store`, so prefetching
 * video streams would double-download and contend with the active playback
 * stream for bandwidth.
 */
internal fun prefetchUrls(entries: List<PeekEntry>, api: LumenApi): List<String> =
    entries.mapNotNull { entry -> api.resolve(entry.item.image_url) }

/**
 * Tracks in-flight Coil prefetches by slideshow position so the ViewModel
 * can dispose the ones that left its window. Prefetches, the visible photo
 * and API calls share one OkHttp dispatcher (5 per host); undisposed stale
 * prefetches starve the photo being displayed when the user skips ahead.
 */
internal class PrefetchTracker {
    private val cancels = LinkedHashMap<Long, () -> Unit>()

    @Synchronized
    fun track(position: Long, cancel: () -> Unit) {
        cancels.put(position, cancel)?.invoke()
    }

    @Synchronized
    fun cancelOutside(keep: Set<Long>) {
        val iter = cancels.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in keep) {
                entry.value.invoke()
                iter.remove()
            }
        }
    }
}

/**
 * Fullscreen playback. The advance countdown starts in `onSuccess` (never on
 * a fixed tick); any D-pad key cancels in-flight peek/prefetch via the VM.
 *
 * Prefetch and display share [ImageRequests], so a prefetched entry is a
 * memory/disk cache hit on display.
 */
@OptIn(UnstableApi::class)
@Composable
fun SlideshowScreen(
    api: LumenApi,
    store: SessionStore,
    albumId: Long? = null,
    /** Picked from the photo grid: the slideshow opens on this position (0-based). */
    startPosition: Long,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit = {},
) {
    val context = LocalContext.current
    val view = LocalView.current
    val rootFocus = remember { FocusRequester() }
    val emptyButtonFocus = remember { FocusRequester() }
    val centerKeyTracker = remember { CenterKeyTracker() }
    val containerSize = LocalWindowInfo.current.containerSize
    val screenW = containerSize.width
    val screenH = containerSize.height
    val imageLoader = remember(context) { SingletonImageLoader.get(context) }
    val videoDataSourceFactory = remember(context) {
        (context.applicationContext as LumenApp).videoDataSourceFactory
    }

    val prefetchTracker = remember { PrefetchTracker() }
    val appContext = context.applicationContext
    val prefetch: (List<PeekEntry>) -> Unit = remember(api, screenW, screenH) {
        { entries ->
            entries.forEach { entry ->
                api.resolve(entry.item.image_url)?.let { url ->
                    val disposable = imageLoader.enqueue(
                        ImageRequests.request(
                            appContext,
                            url,
                            screenW,
                            screenH,
                        ),
                    )
                    prefetchTracker.track(entry.position) { disposable.dispose() }
                }
            }
        }
    }
    val vm: SlideshowViewModel = viewModel(
        key = api.baseUrl.toString() + "#" + (albumId?.toString() ?: "all"),
        factory = SlideshowViewModel.factory(
            api,
            store,
            albumId,
            startPosition,
            prefetch,
            prefetchTracker::cancelOutside,
            canRender4k = supports4k(screenW),
        ),
    )
    val state by vm.state.collectAsStateWithLifecycle()

    // Otherwise the TV screensaver/sleep timer covers the slideshow.
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(Unit) {
        vm.start()
    }

    // Polls from the screen: a paused or single-item slideshow renders nothing new to hang this on.
    LaunchedEffect(state.relinkBanner) {
        while (state.relinkBanner) {
            delay(RELINK_CHECK_MS)
            vm.refreshRelinkBanner()
        }
    }

    val slide = state.slide
    val videoUrl = remember(slide?.item?.id, slide?.item?.kind, slide?.item?.video_url, api) {
        resolveVideoUrl(slide?.item, api)
    }
    val request = remember(slide?.item?.image_url, state.sizeBucket, screenW, screenH) {
        slide?.let { s ->
            api.resolve(s.item.image_url)?.let { url ->
                ImageRequests.request(context, url, screenW, screenH)
            }
        }
    }

    LaunchedEffect(slide) {
        if (slide != null && request == null && videoUrl == null) vm.onSlideUnresolvable()
    }

    val hasSlide = slide != null && (request != null || videoUrl != null)
    // Nothing to show: a message and a way back replace the slide.
    val blocked = state.empty || state.error != null
    LaunchedEffect(blocked, hasSlide) {
        centerKeyTracker.reset()
        val target = if (blocked) emptyButtonFocus else rootFocus
        target.requestFocusSafely()
    }

    // focusable() is load-bearing: focusRequester alone cannot hold focus,
    // so without it onKeyEvent below never fires and the D-pad is dead.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(rootFocus)
            .focusable()
            .onKeyEvent { event ->
                val native = event.nativeKeyEvent
                when (event.key) {
                    Key.DirectionCenter -> {
                        when (native.action) {
                            AndroidKeyEvent.ACTION_DOWN -> {
                                if (centerKeyTracker.onKeyDown(native.repeatCount, native.isLongPress) == CenterKeyAction.OpenSettings) {
                                    onOpenSettings()
                                }
                                true
                            }
                            AndroidKeyEvent.ACTION_UP -> {
                                val (consumed, action) = centerKeyTracker.onKeyUp(native.isCanceled)
                                if (action == CenterKeyAction.TogglePlay) {
                                    vm.togglePlay()
                                }
                                consumed
                            }
                            else -> false
                        }
                    }
                    // Unlike OK, media keys have no long press: they act once, on the way down.
                    Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> {
                        if (native.action == AndroidKeyEvent.ACTION_DOWN && native.repeatCount == 0) {
                            when (event.key) {
                                Key.MediaPlay -> vm.play()
                                Key.MediaPause -> vm.pause()
                                else -> vm.togglePlay()
                            }
                        }
                        true
                    }
                    else -> {
                        if (native.action != AndroidKeyEvent.ACTION_DOWN) {
                            return@onKeyEvent false
                        }
                        when (event.key) {
                            Key.DirectionRight, Key.MediaNext, Key.MediaStepForward, Key.MediaFastForward -> {
                                vm.next(); true
                            }
                            Key.DirectionLeft, Key.MediaPrevious, Key.MediaStepBackward, Key.MediaRewind -> {
                                vm.prev(); true
                            }
                            Key.Menu -> {
                                if (native.repeatCount == 0) onOpenSettings()
                                true
                            }
                            Key.Back, Key.Escape -> {
                                if (native.repeatCount == 0) onBack()
                                true
                            }
                            else -> false
                        }
                    }
                }
            },
    ) {
        if (blocked) {
            Column(
                modifier = Modifier.fillMaxSize().padding(OverscanPadding),
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    state.error
                        ?: if (albumId == null) "No photos yet — sync in admin UI" else "This album has no photos",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Button(
                    onClick = onBack,
                    modifier = Modifier.focusRequester(emptyButtonFocus),
                ) {
                    Text("Back to photos")
                }
            }
        } else if (slide != null && (request != null || videoUrl != null)) {
            // Locale-aware capture date (regional order and 12/24-hour clock
            // come from the device locale, not a fixed pattern); the same
            // text is reused for the caption and the slide announcement.
            val dateText = captureTime(slide.item.taken_at, slide.item.tz_offset)
                .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT))
            val slideDescription = buildString {
                append("Slideshow photo ${slide.position + 1} of ${slide.total}, $dateText")
                slide.item.location?.let { append(", $it") }
            }
            if (videoUrl != null) {
                VideoSlide(
                    slideId = slide.item.id,
                    videoUrl = videoUrl,
                    retryNonce = state.imageRetryNonce,
                    replayNonce = state.videoReplayNonce,
                    posterRequest = request,
                    imageLoader = imageLoader,
                    playing = state.playing,
                    videoDataSourceFactory = videoDataSourceFactory,
                    onReady = vm::onVideoReady,
                    onEnded = vm::onVideoEnded,
                    onError = vm::onVideoError,
                    onFocusLost = vm::pause,
                    initialResumeMs = state.videoResumeMs,
                    onPosition = { vm.onVideoPosition(slide.item.id, it) },
                )
            } else if (request != null) {
                PhotoSlide(
                    request = request,
                    retryNonce = state.imageRetryNonce,
                    imageLoader = imageLoader,
                    onSuccess = { vm.onImageRendered() },
                    onError = { vm.onImageError(it.result.throwable) },
                    contentDescription = slideDescription,
                )
            }
            // Overlay: position + capture date/location.
            Column(
                modifier = Modifier.align(Alignment.BottomStart).padding(OverscanPadding),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // Shadow keeps white text legible over bright photos.
                val captionStyle = TextStyle(
                    shadow = Shadow(
                        color = Color.Black,
                        offset = Offset(0f, 2f),
                        blurRadius = 6f,
                    ),
                )
                Text("${slide.position + 1} / ${slide.total}", style = captionStyle)
                val item = slide.item
                val text = buildString {
                    append(dateText)
                    item.location?.let { append(" • $it") }
                }
                Text(text, style = captionStyle)
            }
            if (state.relinkBanner || state.notice != null) {
                Column(
                    modifier = Modifier.align(Alignment.TopCenter).padding(OverscanPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.relinkBanner) {
                        Text("Account needs relink — open server admin page")
                    }
                    state.notice?.let { Text(it) }
                }
            }
            if (state.reconnecting || !state.playing) {
                Column(
                    modifier = Modifier.align(Alignment.TopEnd).padding(OverscanPadding),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (state.reconnecting) {
                        Text("Reconnecting…")
                    }
                    if (!state.playing) {
                        Text("Paused")
                    }
                }
            }
        } else {
            Centered(state.notice ?: if (state.reconnecting) "Reconnecting…" else "Loading…")
        }
    }
}

@Composable
private fun Centered(text: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.headlineSmall)
    }
}
