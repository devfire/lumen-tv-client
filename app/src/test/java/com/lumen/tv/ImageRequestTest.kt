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

/** The single request builder keys cache entries by URL (memory + disk). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImageRequestTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun requestKeysCacheByUrl() {
        val url = "http://h:8080/v1/media/3/image?size=1080p"
        val req = ImageRequests.request(context, url, 1920, 1080)
        assertEquals(url, req.memoryCacheKey)
        assertEquals(url, req.diskCacheKey)
        assertEquals(Precision.INEXACT, req.precision)
    }

    @Test
    fun requestSizeMatchesScreen() = runTest {
        val req = ImageRequests.request(context, "http://h/x", 1920, 1080)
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
