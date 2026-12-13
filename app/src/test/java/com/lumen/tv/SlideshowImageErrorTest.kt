package com.lumen.tv

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.SlideItem
import com.lumen.tv.ui.SlideshowViewModel
import com.lumen.tv.ui.resolveVideoUrl
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Image-load errors: 409 needs_relink → banner + skip (no demotion);
 * 404 → skip; 502/5xx → retry same; only decode/OOM demotes to 720p once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SlideshowImageErrorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var storeScope: CoroutineScope
    private lateinit var store: SessionStore
    private var unauthorized = false

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = PreferenceDataStoreFactory.create(scope = storeScope) {
            File(tmp.root, "img-${System.nanoTime()}.preferences_pb")
        }
        store = SessionStore(
            ApplicationProvider.getApplicationContext(),
            prefs,
            testTokenCrypto(),
            io = Dispatchers.Unconfined,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        storeScope.cancel()
        Dispatchers.resetMain()
    }

    private fun me(): MockResponse = MockResponse().setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .setBody("""{"device_id":1,"device_name":"T","accounts":[],"item_count":5}""")

    private fun slide(pos: Long): MockResponse = MockResponse().setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .setBody(
            """{"position":$pos,"total":5,
              |"item":{"id":$pos,"taken_at":1,"tz_offset":0,
              |"image_url":"/v1/media/$pos/image?size=1080p"}}""".trimMargin(),
        )

    private fun videoSlide(pos: Long): MockResponse = MockResponse().setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .setBody(
            """{"position":$pos,"total":5,
              |"item":{"id":$pos,"taken_at":1,"tz_offset":0,
              |"image_url":"/v1/media/$pos/image?size=1080p",
              |"kind":"video","video_url":"/v1/media/$pos/video"}}""".trimMargin(),
        )

    private fun vm(albumId: Long? = null): SlideshowViewModel {
        val api = LumenApi(server.url("/"), directOkHttpClient())
        return SlideshowViewModel(
            api,
            store,
            albumId = albumId,
            io = Dispatchers.Main,
            onUnauthorized = { unauthorized = true },
        )
    }

    private suspend fun kotlinx.coroutines.test.TestScope.startAt(pos: Long): SlideshowViewModel {
        server.enqueue(me())
        server.enqueue(slide(pos))
        // onImageRendered fires a peek; with io = Main an unanswered peek
        // would block the test thread on a socket read forever.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"total\":5,\"items\":[]}"),
        )
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        viewModel.onImageRendered()
        runCurrent()
        // Drain the peek request so later takeRequest() calls see slide traffic.
        advanceTimeBy(1_000)
        runCurrent()
        repeat(server.requestCount) { server.takeRequest() }
        return viewModel
    }

    @Test
    fun image409ShowsRelinkBannerAndSkipsWithoutDemotion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        server.enqueue(slide(1))

        viewModel.onImageHttpError(409)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue(viewModel.state.value.relinkBanner)
        assertEquals("1080p", viewModel.state.value.sizeBucket)
        val path = server.takeRequest().path!!
        assertTrue(path.contains("position=0"))
        assertTrue(path.contains("size=1080p"))
    }

    @Test
    fun image404SkipsWithoutDemotion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        server.enqueue(slide(1))

        viewModel.onImageHttpError(404)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertFalse(viewModel.state.value.relinkBanner)
        assertEquals("1080p", viewModel.state.value.sizeBucket)
        assertTrue(server.takeRequest().path!!.contains("position=0"))
    }

    @Test
    fun image502RetriesSameWithoutDemotion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        val nonceBefore = viewModel.state.value.imageRetryNonce
        val requestsBefore = server.requestCount

        viewModel.onImageHttpError(502)
        runCurrent()
        // Capped backoff (5 s), then the screen re-requests the same image.
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals("1080p", viewModel.state.value.sizeBucket)
        assertFalse(viewModel.state.value.relinkBanner)
        assertEquals(0L, viewModel.state.value.slide!!.position)
        assertEquals(nonceBefore + 1, viewModel.state.value.imageRetryNonce)
        // No slide API call: the same image is retried, not the next slide.
        assertEquals(requestsBefore, server.requestCount)
    }

    @Test
    fun decodeFailureDemotesOnceThenSkips() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        server.enqueue(slide(0)) // refetch of current at 720p
        server.enqueue(slide(1)) // skip after second decode failure

        viewModel.onImageDecodeFailure()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals("720p", viewModel.state.value.sizeBucket)
        assertEquals("720p", store.session.first().sizeBucket)
        assertTrue(viewModel.state.value.notice!!.contains("Reduced image quality"))
        assertTrue(server.takeRequest().path!!.contains("size=720p"))

        // A second decode failure retries nothing: skip to next instead.
        viewModel.onImageDecodeFailure()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("720p", viewModel.state.value.sizeBucket)
        assertTrue(viewModel.state.value.notice!!.contains("could not be shown"))
    }

    @Test
    fun albumSlideshowSendsAlbumId() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(slide(0))
        val viewModel = vm(albumId = 7)
        viewModel.start()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("/v1/me", server.takeRequest().path)
        val nextPath = server.takeRequest().path!!
        assertTrue(nextPath.startsWith("/v1/slideshow/next?"))
        assertTrue(nextPath.contains("album_id=7"))
    }

    @Test
    fun image401SignsOutAfterClearingToken() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setPairing("tok", 1, "T")
        var tokenAtCallback: String? = "unset"
        val api = LumenApi(server.url("/"), directOkHttpClient())
        val viewModel = SlideshowViewModel(
            api,
            store,
            io = Dispatchers.Main,
            onUnauthorized = {
                unauthorized = true
                tokenAtCallback = store.cachedToken
            },
        )
        server.enqueue(me())
        server.enqueue(slide(0))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"total\":5,\"items\":[]}"),
        )
        viewModel.start()
        runCurrent()
        viewModel.onImageRendered()
        runCurrent()

        viewModel.onImageHttpError(401)
        runCurrent()

        assertTrue(unauthorized)
        assertNull(tokenAtCallback)
        assertNull(store.cachedToken)
        assertNull(store.session.first().deviceToken)
    }

    @Test
    fun consecutiveImage409AppliesBackoffAndPausesAtCap() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        // Enqueue slides 1..4 for the first 4 skips; the 5th hits the cap and pauses.
        for (pos in 1L..4L) {
            server.enqueue(slide(pos))
        }

        // 1st consecutive skip: immediate (0ms backoff).
        viewModel.onImageHttpError(409)
        runCurrent()
        assertEquals(1L, viewModel.state.value.slide!!.position)
        assertTrue(viewModel.state.value.playing)

        // 2nd consecutive skip: 5s backoff.
        viewModel.onImageHttpError(409)
        runCurrent()
        assertEquals(1L, viewModel.state.value.slide!!.position) // Not yet skipped
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(1L, viewModel.state.value.slide!!.position)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2L, viewModel.state.value.slide!!.position)

        // 3rd consecutive skip: 10s backoff.
        viewModel.onImageHttpError(409)
        runCurrent()
        advanceTimeBy(9_999)
        runCurrent()
        assertEquals(2L, viewModel.state.value.slide!!.position)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3L, viewModel.state.value.slide!!.position)

        // 4th consecutive skip: 20s backoff.
        viewModel.onImageHttpError(409)
        runCurrent()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(4L, viewModel.state.value.slide!!.position)

        // 5th consecutive skip: reaches cap (5) -> pauses, no more requests.
        val requestsBeforeCap = server.requestCount
        viewModel.onImageHttpError(409)
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()

        assertFalse(viewModel.state.value.playing)
        assertTrue(viewModel.state.value.relinkBanner)
        assertTrue(viewModel.state.value.notice!!.contains("paused"))
        assertEquals(requestsBeforeCap, server.requestCount)
    }

    @Test
    fun singlePhotoAlbumPausesImmediatelyOnBrokenImage() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"position":0,"total":1,"item":{"id":0,"taken_at":1,"tz_offset":0,"image_url":"/v1/media/0/image?size=1080p"}}""",
                ),
        )
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        val requestsBefore = server.requestCount

        viewModel.onImageHttpError(404)
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()

        assertFalse(viewModel.state.value.playing)
        assertTrue(viewModel.state.value.notice!!.contains("paused"))
        assertEquals(requestsBefore, server.requestCount)
    }

    @Test
    fun settingsSizeBucketChangeAppliesImmediatelyToActiveSlideshow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        server.enqueue(slide(0)) // refetch current slide at 720p

        store.setSizeBucket("720p")
        runCurrent()

        assertEquals("720p", viewModel.state.value.sizeBucket)
        val refetchPath = server.takeRequest().path!!
        assertTrue(refetchPath.startsWith("/v1/slideshow/prev?"))
        assertTrue(refetchPath.contains("size=720p"))
    }

    @Test
    fun settingsIntervalChangeReschedulesActiveAdvance() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setIntervalSecs(60)
        val viewModel = startAt(0)
        server.enqueue(slide(1))

        // Shorten interval from 60s to 5s while on slide 0.
        store.setIntervalSecs(5)
        runCurrent()

        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(1L, viewModel.state.value.slide!!.position)
    }

    @Test
    fun resolveVideoUrlBranchesOnKindAndSafePath() {
        val api = LumenApi(server.url("/"), directOkHttpClient())
        val base = SlideItem(id = 7, taken_at = 1, tz_offset = 0, image_url = "/v1/media/7/image?size=1080p")

        assertEquals(
            server.url("/v1/media/7/video").toString(),
            resolveVideoUrl(base.copy(kind = "video", video_url = "/v1/media/7/video"), api),
        )
        assertNull(resolveVideoUrl(base.copy(kind = "photo", video_url = "/v1/media/7/video"), api))
        assertNull(resolveVideoUrl(base.copy(kind = "video", video_url = null), api))
        assertNull(resolveVideoUrl(base.copy(kind = "video", video_url = "https://evil.example/v.mp4"), api))
    }

    @Test
    fun videoReadyPersistsPositionWithoutTimerAndEndedAdvances() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(videoSlide(2))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"total\":5,\"items\":[]}"),
        )
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        viewModel.onVideoReady()
        runCurrent()
        repeat(server.requestCount) { server.takeRequest() }
        val requestsAfterReady = server.requestCount

        assertFalse(viewModel.state.value.loading)
        assertEquals(2L, store.session.first().position)

        // Interval timer and settings changes must not advance or refetch a video.
        advanceTimeBy(120_000)
        runCurrent()
        store.setSizeBucket("720p")
        store.setIntervalSecs(5)
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("720p", viewModel.state.value.sizeBucket)
        assertEquals(requestsAfterReady, server.requestCount)

        // Ending while playing advances via next().
        server.enqueue(slide(3))
        viewModel.onVideoEnded()
        runCurrent()
        assertEquals(3L, viewModel.state.value.slide!!.position)
    }

    @Test
    fun videoPauseBlocksEndedAdvanceUntilResume() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(videoSlide(0))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"total\":5,\"items\":[]}"),
        )
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        viewModel.onVideoReady()
        runCurrent()
        val requestsAfterReady = server.requestCount

        viewModel.togglePlay()
        assertFalse(viewModel.state.value.playing)

        // Paused video does not advance on ended.
        viewModel.onVideoEnded()
        runCurrent()
        assertEquals(0L, viewModel.state.value.slide!!.position)
        assertEquals(requestsAfterReady, server.requestCount)

        // Resuming after end advances to the next slide.
        server.enqueue(slide(1))
        viewModel.togglePlay()
        runCurrent()
        assertTrue(viewModel.state.value.playing)
        assertEquals(1L, viewModel.state.value.slide!!.position)
    }
}
