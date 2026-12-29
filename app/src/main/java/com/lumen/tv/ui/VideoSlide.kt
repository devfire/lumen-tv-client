package com.lumen.tv.ui

import android.graphics.Color as AndroidColor
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest

private val MOVIE_AUDIO = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA)
    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
    .build()

/**
 * Buffering with no new data for this long is a playback error (Media3 waits 10
 * minutes by default). Longer than the video client's read timeout, so that the
 * player can first reconnect and carry on from where it was.
 */
private const val STUCK_BUFFERING_TIMEOUT_MS = 90_000

/**
 * One video slide. The player exists only while the activity is started:
 * Home stops the activity without disposing the composition, so releasing on
 * stop is what ends audio, streaming and decoding. Coming back resumes at the
 * same position. So does an error retry ([retryNonce]: the position saved
 * when the failed player was released carries over). A first show starts at
 * [initialResumeMs] (the persisted position, so a restart resumes too); only
 * a replay ([replayNonce], which the caller resets to 0) or a different slide
 * starts from the beginning. On release the position is reported through
 * [onPosition] — except after the video ended, which restarts from zero.
 *
 * [onFocusLost] reports that another app took audio focus for good, which
 * pauses the player behind the caller's back.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun VideoSlide(
    slideId: Long,
    videoUrl: String,
    retryNonce: Int,
    replayNonce: Int,
    posterRequest: ImageRequest?,
    imageLoader: ImageLoader,
    playing: Boolean,
    videoDataSourceFactory: DataSource.Factory,
    onReady: () -> Unit,
    onEnded: () -> Unit,
    onError: (PlaybackException) -> Unit,
    onFocusLost: () -> Unit,
    initialResumeMs: Long = 0L,
    onPosition: (Long) -> Unit = {},
) {
    val context = LocalContext.current
    val currentPlaying by rememberUpdatedState(playing)
    val currentOnReady by rememberUpdatedState(onReady)
    val currentOnEnded by rememberUpdatedState(onEnded)
    val currentOnError by rememberUpdatedState(onError)
    val currentOnFocusLost by rememberUpdatedState(onFocusLost)
    var firstFrameRendered by remember(slideId, videoUrl, retryNonce, replayNonce) { mutableStateOf(false) }
    // Not keyed on retryNonce: a retry keeps the position saved on release below.
    var resumeMs by remember(slideId, videoUrl, replayNonce) { mutableLongStateOf(initialResumeMs) }
    var ended by remember(slideId, videoUrl, replayNonce) { mutableStateOf(false) }
    var player by remember { mutableStateOf<ExoPlayer?>(null) }

    LifecycleStartEffect(slideId, videoUrl, retryNonce, replayNonce) {
        val started = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(videoDataSourceFactory))
            .setAudioAttributes(MOVIE_AUDIO, /* handleAudioFocus = */ true)
            .setStuckBufferingDetectionTimeoutMs(STUCK_BUFFERING_TIMEOUT_MS)
            .build()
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
                    Player.STATE_ENDED -> {
                        ended = true
                        currentOnEnded()
                    }
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS && currentPlaying) {
                    currentOnFocusLost()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                currentOnError(error)
            }
        }
        started.addListener(listener)
        started.setMediaItem(MediaItem.fromUri(videoUrl), resumeMs)
        started.playWhenReady = currentPlaying
        started.prepare()
        player = started
        onStopOrDispose {
            resumeMs = started.currentPosition
            // A finished video must not resurrect its end position on the next show.
            if (!ended) onPosition(resumeMs)
            firstFrameRendered = false
            started.removeListener(listener)
            started.release()
            player = null
        }
    }

    LaunchedEffect(player, playing) {
        player?.playWhenReady = playing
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
                }
            },
            update = { view -> view.player = player },
            onRelease = { view -> view.player = null },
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
