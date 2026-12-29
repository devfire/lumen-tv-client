package com.lumen.tv

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import coil3.ImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import com.lumen.tv.data.ImageRequests
import com.lumen.tv.ui.PhotoSlide
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PhotoSlideRetryTest {
    @Test
    fun newRetryNonceLoadsTheFailedPhotoAgain() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var loads = 0
        val loader = ImageLoader.Builder(activity)
            .coroutineContext(Dispatchers.Unconfined)
            .components {
                add(
                    Interceptor { chain ->
                        loads++
                        ErrorResult(null, chain.request, IOException("502"))
                    },
                )
            }
            .build()
        val request = ImageRequests.request(activity, "http://h/v1/media/1/image", 1920, 1080)
        val nonce = mutableIntStateOf(0)
        activity.setContent {
            PhotoSlide(request, nonce.intValue, loader, onSuccess = {}, onError = {})
        }
        // idleFor (as in GridFocusTest): bare idle() does not advance the
        // frame-delayed recomposition when earlier tests have posted tasks
        // to the shared Robolectric looper.
        fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        idle()
        assertEquals(1, loads)

        nonce.intValue = 1
        idle()
        assertEquals(2, loads)
    }
}
