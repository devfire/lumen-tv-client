package com.lumen.tv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil3.size.Precision
import com.lumen.tv.data.ImageRequests
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Prefetch and display must produce identical cache keys (memory + disk). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImageRequestTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun prefetchAndDisplayShareKeys() {
        val url = "http://h:8080/v1/media/3/image?size=1080p"
        val display = ImageRequests.display(context, url, 1920, 1080)
        val prefetch = ImageRequests.prefetch(context, url, 1920, 1080)
        assertEquals(display.memoryCacheKey, prefetch.memoryCacheKey)
        assertEquals(display.diskCacheKey, prefetch.diskCacheKey)
        assertEquals(url, display.memoryCacheKey)
        assertEquals(url, display.diskCacheKey)
        assertEquals(Precision.INEXACT, display.precision)
    }

    @Test
    fun requestSizeMatchesScreen() = runTest {
        val req = ImageRequests.display(context, "http://h/x", 1920, 1080)
        assertEquals(1920, (req.sizeResolver.size().width as coil3.size.Dimension.Pixels).px)
        assertEquals(1080, (req.sizeResolver.size().height as coil3.size.Dimension.Pixels).px)
    }

    @Test
    fun imageLoaderConfiguresBoundedCaches() {
        val app = context.applicationContext as LumenApp
        val loader = app.newImageLoader(context)
        try {
            assertNotNull(loader.memoryCache)
            assertNotNull(loader.diskCache)
            assertEquals(IMAGE_DISK_CACHE_MAX_BYTES, loader.diskCache!!.maxSize)
        } finally {
            loader.shutdown()
        }
    }
}
