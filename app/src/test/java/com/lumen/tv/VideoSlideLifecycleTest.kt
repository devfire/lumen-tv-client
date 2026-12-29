package com.lumen.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil3.ImageLoader
import com.lumen.tv.ui.VideoSlide
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoSlideLifecycleTest {
    @Test
    fun leavingTheAppReleasesThePlayerAndReturningStartsANewOne() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            VideoSlide(
                slideId = 1,
                videoUrl = "http://h/v1/media/1/video",
                retryNonce = 0,
                replayNonce = 0,
                posterRequest = null,
                imageLoader = ImageLoader(activity),
                playing = true,
                videoDataSourceFactory = DataSource.Factory { ByteArrayDataSource(ByteArray(1)) },
                onReady = {},
                onEnded = {},
                onError = {},
                onFocusLost = {},
            )
        }
        // Same idleFor pattern as PhotoSlideRetryTest/GridFocusTest: bare
        // idle() misses frame-delayed recomposition in the shared sandbox.
        fun player(): ExoPlayer {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            return activity.window.decorView.findPlayerView()!!.player as ExoPlayer
        }
        val first = player()
        assertFalse(first.isReleased)

        controller.pause().stop()
        assertTrue(first.isReleased)

        controller.restart().start().resume()
        assertFalse(player().isReleased)
    }

    private fun View.findPlayerView(): PlayerView? = this as? PlayerView
        ?: (this as? ViewGroup)?.let { group ->
            (0 until group.childCount).firstNotNullOfOrNull { group.getChildAt(it).findPlayerView() }
        }
}
