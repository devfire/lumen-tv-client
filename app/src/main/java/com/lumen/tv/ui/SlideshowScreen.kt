package com.lumen.tv.ui

import android.graphics.Color as AndroidColor
import android.view.KeyEvent as AndroidKeyEvent
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.network.HttpException
import coil3.request.ImageRequest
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

private val DATE_FMT = DateTimeFormatter.ofPattern("d MMM yyyy HH:mm")

/** TVs crop ~5% at the edges (overscan); 48dp keeps overlays in the safe area. */
private val OverscanPadding = 48.dp

internal enum class CenterKeyAction {
    None,
    TogglePlay,
    OpenSettings,
}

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

    fun onKeyUp(isCanceled: Boolean): Pair<Boolean, CenterKeyAction> {
        val wasDown = down
        val wasLongPress = longPressFired
        down = false
        longPressFired = false
        if (!wasDown) return false to CenterKeyAction.None
        val action = if (!wasLongPress && !isCanceled) CenterKeyAction.TogglePlay else CenterKeyAction.None
        return true to action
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
    onUnauthorized: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit = {},
) {
    val context = LocalContext.current
    val view = LocalView.current
    val rootFocus = remember { FocusRequester() }
    val emptyButtonFocus = remember { FocusRequester() }
    val noticeButtonFocus = remember { FocusRequester() }
    val centerKeyTracker = remember { CenterKeyTracker() }
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val screenW = with(density) { config.screenWidthDp.dp.roundToPx() }
    val screenH = with(density) { config.screenHeightDp.dp.roundToPx() }
    val imageLoader = remember(context) { SingletonImageLoader.get(context) }
    val videoDataSourceFactory = remember(context) {
        (context.applicationContext as LumenApp).videoDataSourceFactory
    }

    val prefetch: (List<PeekEntry>, String) -> Unit = remember(api, screenW, screenH) {
        { entries, _ ->
            prefetchUrls(entries, api).forEach { url ->
                imageLoader.enqueue(
                    ImageRequests.prefetch(
                        context,
                        url,
                        screenW,
                        screenH,
                    ),
                )
            }
        }
    }
    val vm: SlideshowViewModel = viewModel(
        key = api.baseUrl.toString() + "#" + (albumId?.toString() ?: "all"),
        factory = SlideshowViewModel.factory(api, store, albumId, startPosition, prefetch, onUnauthorized),
    )
    val state by vm.state.collectAsState()

    // Otherwise the TV screensaver/sleep timer covers the slideshow.
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(Unit) {
        vm.start()
    }

    val slide = state.slide
    val videoUrl = remember(slide?.item?.id, slide?.item?.kind, slide?.item?.video_url, api) {
        resolveVideoUrl(slide?.item, api)
    }
    val request = remember(slide?.item?.image_url, state.sizeBucket, state.imageRetryNonce, screenW, screenH) {
        slide?.let { s ->
            api.resolve(s.item.image_url)?.let { url ->
                ImageRequests.display(context, url, screenW, screenH)
            }
        }
    }

    val hasSlide = slide != null && (request != null || videoUrl != null)
    LaunchedEffect(state.empty, state.notice != null, hasSlide) {
        centerKeyTracker.reset()
        val target = when {
            state.empty -> emptyButtonFocus
            hasSlide && state.notice != null -> noticeButtonFocus
            else -> rootFocus
        }
        try {
            target.requestFocus()
        } catch (_: IllegalStateException) {
        }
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
                    Key.DirectionCenter, Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> {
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
                    else -> {
                        if (native.action != AndroidKeyEvent.ACTION_DOWN) {
                            return@onKeyEvent false
                        }
                        when (event.key) {
                            Key.DirectionRight, Key.MediaNext, Key.MediaStepForward -> {
                                vm.next(); true
                            }
                            Key.DirectionLeft, Key.MediaPrevious, Key.MediaStepBackward -> {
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
        if (state.empty) {
            Column(
                modifier = Modifier.fillMaxSize().padding(OverscanPadding),
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (albumId == null) "No photos yet — sync in admin UI" else "This album has no photos",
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
            if (videoUrl != null) {
                VideoSlide(
                    slideId = slide.item.id,
                    videoUrl = videoUrl,
                    retryNonce = state.imageRetryNonce,
                    posterRequest = request,
                    imageLoader = imageLoader,
                    playing = state.playing,
                    videoDataSourceFactory = videoDataSourceFactory,
                    onReady = vm::onVideoReady,
                    onEnded = vm::onVideoEnded,
                    onError = vm::onVideoError,
                )
            } else if (request != null) {
                AsyncImage(
                    model = request,
                    contentDescription = "Slideshow photo",
                    modifier = Modifier.fillMaxSize(),
                    imageLoader = imageLoader,
                    contentScale = ContentScale.Fit,
                    onSuccess = { vm.onImageRendered() },
                    onError = { err ->
                        // Only genuine decode/memory failures may demote quality;
                        // HTTP errors branch on status, I/O errors retry the same image.
                        when (val t = err.result.throwable) {
                            is HttpException -> vm.onImageHttpError(t.response.code)
                            is java.io.IOException -> vm.onImageNetworkError()
                            else -> vm.onImageDecodeFailure()
                        }
                    },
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
                    append(captureTime(item.taken_at, item.tz_offset).format(DATE_FMT))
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
                    state.notice?.let { noticeText ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(noticeText)
                            Button(
                                onClick = vm::dismissNotice,
                                modifier = Modifier.focusRequester(noticeButtonFocus),
                            ) {
                                Text("OK")
                            }
                        }
                    }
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
            Centered(if (state.reconnecting) "Reconnecting…" else "Loading…")
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun VideoSlide(
    slideId: Long,
    videoUrl: String,
    retryNonce: Int,
    posterRequest: ImageRequest?,
    imageLoader: ImageLoader,
    playing: Boolean,
    videoDataSourceFactory: DataSource.Factory,
    onReady: () -> Unit,
    onEnded: () -> Unit,
    onError: (PlaybackException) -> Unit,
) {
    val context = LocalContext.current
    val currentOnReady by rememberUpdatedState(onReady)
    val currentOnEnded by rememberUpdatedState(onEnded)
    val currentOnError by rememberUpdatedState(onError)
    var firstFrameRendered by remember(slideId, retryNonce) { mutableStateOf(false) }

    val player = remember(slideId, videoUrl, retryNonce) {
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(videoDataSourceFactory))
            .build()
    }

    DisposableEffect(player) {
        var readyNotified = false
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        if (!readyNotified) {
                            readyNotified = true
                            currentOnReady()
                        }
                    }
                    Player.STATE_ENDED -> currentOnEnded()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                currentOnError(error)
            }
        }
        player.addListener(listener)
        player.setMediaItem(MediaItem.fromUri(videoUrl))
        player.playWhenReady = playing
        player.prepare()
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(player, playing) {
        player.playWhenReady = playing
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    isFocusable = false
                    isFocusableInTouchMode = false
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setShutterBackgroundColor(AndroidColor.TRANSPARENT)
                    this.player = player
                }
            },
            update = { view ->
                if (view.player !== player) {
                    view.player = player
                }
            },
            onRelease = { view ->
                view.player = null
            },
            modifier = Modifier.fillMaxSize(),
        )
        // Render poster over PlayerView until the first frame arrives so
        // SurfaceView hole-punching does not show black while buffering.
        if (!firstFrameRendered && posterRequest != null) {
            AsyncImage(
                model = posterRequest,
                contentDescription = "Slideshow video poster",
                modifier = Modifier.fillMaxSize(),
                imageLoader = imageLoader,
                contentScale = ContentScale.Fit,
            )
        }
    }
}

@Composable
private fun Centered(text: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.headlineSmall)
    }
}
