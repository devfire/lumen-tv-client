package com.lumen.tv

import android.graphics.ImageDecoder
import androidx.annotation.OptIn
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.PeekEntry
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.SizeBucket
import com.lumen.tv.data.SlideItem
import com.lumen.tv.ui.MediaErrorAction
import com.lumen.tv.ui.SlideshowViewModel
import com.lumen.tv.ui.classifyVideoError
import com.lumen.tv.ui.PrefetchTracker
import com.lumen.tv.ui.prefetchUrls
import com.lumen.tv.ui.resolveVideoUrl
import java.io.File
import java.io.IOException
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
 * other permanent 4xx → skip; 5xx → retry same, capped; only decode/OOM
 * demotes to 720p once, without saving it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SlideshowImageErrorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var storeScope: CoroutineScope
    private lateinit var store: SessionStore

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

    private fun videoSlide(pos: Long, total: Long = 5): MockResponse = MockResponse().setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .setBody(
            """{"position":$pos,"total":$total,
              |"item":{"id":$pos,"taken_at":1,"tz_offset":0,
              |"image_url":"/v1/media/$pos/image?size=1080p",
              |"kind":"video","video_url":"/v1/media/$pos/video"}}""".trimMargin(),
        )

    @OptIn(UnstableApi::class)
    private fun ioVideoError(): PlaybackException =
        PlaybackException("io", IOException("reset"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)

    @OptIn(UnstableApi::class)
    private fun httpVideoError(code: Int): PlaybackException {
        val cause = HttpDataSource.InvalidResponseCodeException(
            code,
            null,
            null,
            emptyMap(),
            DataSpec.Builder().setUri("http://localhost/v1/media/0/video").build(),
            ByteArray(0),
        )
        return PlaybackException("HTTP $code", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
    }

    private fun peek(positions: List<Long>, total: Long = 5): MockResponse {
        val items = positions.joinToString(",") { pos ->
            """{"position":$pos,"item":{"id":$pos,"taken_at":1,"tz_offset":0,"image_url":"/v1/media/$pos/image?size=1080p"}}"""
        }
        return MockResponse().setResponseCode(200)
            .addHeader("Content-Type", "application/json")
            .setBody("""{"total":$total,"items":[$items]}""")
    }

    private fun vm(
        albumId: Long? = null,
        startPosition: Long? = null,
        canRender4k: Boolean = true,
    ): SlideshowViewModel {
        val api = LumenApi(server.url("/"), directOkHttpClient())
        return SlideshowViewModel(
            api,
            store,
            albumId = albumId,
            startPosition = startPosition,
            io = Dispatchers.Main,
            canRender4k = canRender4k,
        )
    }

    private suspend fun kotlinx.coroutines.test.TestScope.startAt(
        pos: Long,
        canRender4k: Boolean = true,
    ): SlideshowViewModel {
        server.enqueue(me())
        server.enqueue(slide(pos))
        // onImageRendered fires a peek; with io = Main an unanswered peek
        // would block the test thread on a socket read forever.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"total\":5,\"items\":[]}"),
        )
        // Second peek: the window fill seeds predecessors behind the slide.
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
    fun stored4kIsCappedTo1080pOn1080pSurface() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setSizeBucket(SizeBucket.K4)
        // No onImageRendered: no window fill and no advance timer, so the
        // post-body idle drain issues no request.
        server.enqueue(me())
        server.enqueue(slide(0))
        val viewModel = vm(canRender4k = false)
        viewModel.start()
        runCurrent()
        assertEquals(SizeBucket.P1080, viewModel.state.value.sizeBucket)
    }

    @Test
    fun rejectedFetchIsAnErrorButA404BeforeABlipStillRecovers() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)

        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"not_found","message":""}}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(slide(0))
        viewModel.onImageHttpError(404)
        advanceTimeBy(6_000)
        assertFalse(viewModel.state.value.empty)
        assertNull(viewModel.state.value.error)

        server.enqueue(MockResponse().setResponseCode(403))
        viewModel.onImageHttpError(404)
        advanceTimeBy(60_000)
        assertFalse(viewModel.state.value.empty)
        assertEquals("Could not load photos — the server returned HTTP 403", viewModel.state.value.error)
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
        assertEquals(SizeBucket.P1080, viewModel.state.value.sizeBucket)
        val path = server.takeRequest().path!!
        assertTrue(path.contains("position=0"))
        assertTrue(path.contains("size=1080p"))
    }

    @Test
    fun skipNoticeAndRelinkBannerClearThemselves() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        server.enqueue(slide(1))
        viewModel.onImageHttpError(409)
        runCurrent()
        advanceTimeBy(5_001)
        assertNull(viewModel.state.value.notice)

        server.enqueue(me()) // No account needs relink any more.
        viewModel.refreshRelinkBanner()
        assertFalse(viewModel.state.value.relinkBanner)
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
        assertEquals(SizeBucket.P1080, viewModel.state.value.sizeBucket)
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

        assertEquals(SizeBucket.P1080, viewModel.state.value.sizeBucket)
        assertFalse(viewModel.state.value.relinkBanner)
        assertEquals(0L, viewModel.state.value.slide!!.position)
        assertEquals(nonceBefore + 1, viewModel.state.value.imageRetryNonce)
        // No slide API call: the same image is retried, not the next slide.
        assertEquals(requestsBefore, server.requestCount)
    }

    @Test
    fun persistent502SkipsAfterFourRetries() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        val requestsBefore = server.requestCount

        repeat(4) {
            viewModel.onImageHttpError(502)
            advanceTimeBy(60_000)
            runCurrent()
        }
        assertEquals(requestsBefore, server.requestCount)

        server.enqueue(slide(1))
        viewModel.onImageHttpError(502)
        runCurrent()

        assertEquals(1L, viewModel.state.value.slide!!.position)
        assertTrue(viewModel.state.value.playing)
    }

    @Test
    fun persistentPhotoIoErrorSkipsAfterFourRetries() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)

        repeat(4) {
            viewModel.onImageError(IOException("reset"))
            advanceTimeBy(60_000)
            runCurrent()
        }
        assertEquals(0L, viewModel.state.value.slide!!.position)

        server.enqueue(slide(1))
        viewModel.onImageError(IOException("reset"))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1L, viewModel.state.value.slide!!.position)
        assertTrue(viewModel.state.value.playing)
    }

    @Test
    fun decodeFailureDemotesOnceThenSkips() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        server.enqueue(slide(0)) // refetch of current at 720p
        server.enqueue(slide(1)) // skip after second decode failure

        // API 28+ reports corrupt data with an IOException subclass.
        val corrupt = ImageDecoder.DecodeException::class.java.declaredConstructors
            .single { it.parameterCount == 3 }
            .apply { isAccessible = true }
            .newInstance(ImageDecoder.DecodeException.SOURCE_MALFORMED_DATA, null, null) as IOException
        viewModel.onImageError(corrupt)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(SizeBucket.P720, viewModel.state.value.sizeBucket)
        assertEquals(SizeBucket.P1080, store.session.first().sizeBucket)
        assertTrue(viewModel.state.value.notice!!.contains("Reduced image quality"))
        assertTrue(server.takeRequest().path!!.contains("size=720p"))

        // An unrelated settings change must not undo the fallback.
        store.setIntervalSecs(30)
        runCurrent()
        assertEquals(SizeBucket.P720, viewModel.state.value.sizeBucket)

        // A second decode failure retries nothing: skip to next instead.
        viewModel.onImageDecodeFailure()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(SizeBucket.P720, viewModel.state.value.sizeBucket)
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
        val api = LumenApi(server.url("/"), directOkHttpClient())
        val viewModel = SlideshowViewModel(
            api,
            store,
            io = Dispatchers.Main,
        )
        server.enqueue(me())
        server.enqueue(slide(0))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"total\":5,\"items\":[]}"),
        )
        // Second peek: the window fill seeds predecessors behind the slide.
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

        // Clearing the token is the sign-out; NavGraph routes to pairing on it.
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

        store.setSizeBucket(SizeBucket.P720)
        runCurrent()

        assertEquals(SizeBucket.P720, viewModel.state.value.sizeBucket)
        val refetchPath = server.takeRequest().path!!
        // Re-fetch goes through LumenApi.slideAt (next aimed one back); at position 0 it omits position.
        assertTrue(refetchPath.startsWith("/v1/slideshow/next?"))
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
        // Second peek: the window fill seeds predecessors behind the slide.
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

        // Interval timer and settings changes must not advance or refetch a video.
        advanceTimeBy(120_000)
        runCurrent()
        store.setSizeBucket(SizeBucket.P720)
        store.setIntervalSecs(5)
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(SizeBucket.P720, viewModel.state.value.sizeBucket)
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
        // Second peek: the window fill seeds predecessors behind the slide.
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

    @Test
    fun playAndPauseAreIdempotent() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = vm()

        viewModel.play()
        assertTrue(viewModel.state.value.playing)
        viewModel.pause()
        viewModel.pause()
        assertFalse(viewModel.state.value.playing)
    }

    @Test
    fun onlyVideoReplaysWhenItEnds() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(videoSlide(0, total = 1))
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        fun ready() {
            server.enqueue(peek(listOf(0), total = 1))
            viewModel.onVideoReady()
            runCurrent()
        }

        ready()
        viewModel.onVideoEnded()
        assertEquals(1, viewModel.state.value.videoReplayNonce)
        // A replay is not a retry: the retry nonce (which resumes) must not move.
        assertEquals(0, viewModel.state.value.imageRetryNonce)

        // Ending while paused replays on resume.
        ready()
        viewModel.togglePlay()
        viewModel.onVideoEnded()
        assertEquals(1, viewModel.state.value.videoReplayNonce)
        viewModel.togglePlay()
        assertEquals(2, viewModel.state.value.videoReplayNonce)
    }

    @Test
    fun persistentVideoStallSkipsAfterFourRetries() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(videoSlide(0, total = 5))
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        val nonceBefore = viewModel.state.value.imageRetryNonce

        repeat(4) {
            viewModel.onVideoError(ioVideoError())
            advanceTimeBy(60_000)
            runCurrent()
        }
        assertEquals(0L, viewModel.state.value.slide!!.position)
        assertEquals(nonceBefore + 4, viewModel.state.value.imageRetryNonce)
        assertEquals(0, viewModel.state.value.videoReplayNonce)
        assertTrue(viewModel.state.value.playing)

        server.enqueue(videoSlide(1, total = 5))
        viewModel.onVideoError(ioVideoError())
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1L, viewModel.state.value.slide!!.position)
        assertTrue(viewModel.state.value.playing)
        assertTrue(viewModel.state.value.notice!!.contains("skipped"))
    }

    @Test
    fun persistentVideoStallInSingleItemSlideshowPausesAfterFourRetries() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(videoSlide(0, total = 1))
        val viewModel = vm()
        viewModel.start()
        runCurrent()

        repeat(4) {
            viewModel.onVideoError(ioVideoError())
            advanceTimeBy(60_000)
            runCurrent()
        }
        assertTrue(viewModel.state.value.playing)

        val requestsBefore = server.requestCount
        viewModel.onVideoError(ioVideoError())
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertFalse(viewModel.state.value.playing)
        assertEquals(0L, viewModel.state.value.slide!!.position)
        assertTrue(viewModel.state.value.notice!!.contains("paused"))
        assertEquals(requestsBefore, server.requestCount)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun classifyVideoErrorMapsHttpIoAndCodecErrors() {
        assertEquals(MediaErrorAction.SignOut, classifyVideoError(httpVideoError(401)))

        val relink = classifyVideoError(httpVideoError(409)) as MediaErrorAction.Skip
        assertTrue(relink.relink)

        for (status in listOf(400, 403, 404, 410, 413)) {
            val skip = classifyVideoError(httpVideoError(status)) as MediaErrorAction.Skip
            assertFalse(skip.relink)
        }
        for (status in listOf(408, 429, 502)) {
            assertEquals(MediaErrorAction.Retry, classifyVideoError(httpVideoError(status)))
        }
        assertEquals(MediaErrorAction.Retry, classifyVideoError(ioVideoError()))
        assertEquals(
            MediaErrorAction.Retry,
            classifyVideoError(PlaybackException("stall", null, PlaybackException.ERROR_CODE_TIMEOUT)),
        )

        val codec = classifyVideoError(
            PlaybackException("codec", null, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED),
        ) as MediaErrorAction.Skip
        assertFalse(codec.relink)
    }

    @Test
    fun video401SignsOutAfterClearingToken() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setPairing("tok", 1, "T")
        server.enqueue(me())
        server.enqueue(videoSlide(0))
        val viewModel = vm()
        viewModel.start()
        runCurrent()

        viewModel.onVideoError(httpVideoError(401))
        runCurrent()

        assertNull(store.cachedToken)
        assertNull(store.session.first().deviceToken)
    }

    @Test
    fun videoErrorsRetrySkipAndPauseAtCapWithoutDemotion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(videoSlide(0, total = 2))
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        val nonceBefore = viewModel.state.value.imageRetryNonce
        val requestsBeforeRetry = server.requestCount

        // 502 retries same video via nonce without advancing or demoting.
        viewModel.onVideoError(httpVideoError(502))
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(nonceBefore + 1, viewModel.state.value.imageRetryNonce)
        assertEquals(requestsBeforeRetry, server.requestCount)
        assertEquals(SizeBucket.P1080, viewModel.state.value.sizeBucket)

        // 404 shows skip notice and advances without 720p demotion.
        server.enqueue(videoSlide(1, total = 2))
        viewModel.onVideoError(httpVideoError(404))
        runCurrent()
        assertTrue(viewModel.state.value.notice!!.contains("skipped"))
        assertEquals(1L, viewModel.state.value.slide!!.position)
        assertEquals(SizeBucket.P1080, viewModel.state.value.sizeBucket)

        // 409 sets relink banner and hits consecutive-skip cap (total = 2) -> pauses.
        val requestsBeforeCap = server.requestCount
        viewModel.onVideoError(httpVideoError(409))
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(viewModel.state.value.relinkBanner)
        assertFalse(viewModel.state.value.playing)
        assertTrue(viewModel.state.value.notice!!.contains("paused"))
        assertEquals(SizeBucket.P1080, viewModel.state.value.sizeBucket)
        assertEquals(requestsBeforeCap, server.requestCount)
    }

    @Test
    fun windowedStepsResolveLocallyInBothDirectionsAndWrap() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(slide(0))
        server.enqueue(peek(listOf(1, 2))) // ahead window
        server.enqueue(peek(listOf(3, 4))) // behind seed
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        viewModel.onImageRendered()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        repeat(server.requestCount) { server.takeRequest() }
        val requestsAfterFill = server.requestCount

        viewModel.next()
        assertEquals(1L, viewModel.state.value.slide!!.position)
        viewModel.next()
        assertEquals(2L, viewModel.state.value.slide!!.position)
        viewModel.prev()
        assertEquals(1L, viewModel.state.value.slide!!.position)
        viewModel.prev()
        assertEquals(0L, viewModel.state.value.slide!!.position)
        viewModel.prev() // wraps to the behind-seeded last slide
        assertEquals(4L, viewModel.state.value.slide!!.position)
        viewModel.next() // wraps forward again
        assertEquals(0L, viewModel.state.value.slide!!.position)

        // Every step above was served from the local window.
        assertEquals(requestsAfterFill, server.requestCount)
    }

    @Test
    fun pressBeforeFirstSlideStepsFromThePickedPhoto() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(me())
        server.enqueue(slide(3))
        server.enqueue(slide(4))
        val viewModel = vm(startPosition = 3)

        viewModel.start()
        viewModel.next() // Nothing is loaded yet.
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(4L, viewModel.state.value.slide!!.position)
        server.takeRequest() // me
        assertTrue(server.takeRequest().path!!.contains("position=2")) // opens on the picked photo
        assertTrue(server.takeRequest().path!!.contains("position=3")) // then steps right from it
    }

    @Test
    fun windowMissFallsBackToServerNext() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0) // peek returns no items: window holds only slide 0
        server.enqueue(slide(1))

        viewModel.next()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(1L, viewModel.state.value.slide!!.position)
        val path = server.takeRequest().path!!
        assertTrue(path.startsWith("/v1/slideshow/next"))
        assertTrue(path.contains("position=0")) // slideNext aimed one before the landing slide
    }

    @Test
    fun rapidNextPressesCoalesceIntoOneLandingFetch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0) // window holds only slide 0
        server.enqueue(slide(3))
        val requestsBefore = server.requestCount

        // Three presses before the jump coroutine runs: one fetch, landing on 3.
        viewModel.next()
        viewModel.next()
        viewModel.next()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(3L, viewModel.state.value.slide!!.position)
        assertEquals(requestsBefore + 1, server.requestCount)
        val path = server.takeRequest().path!!
        assertTrue(path.startsWith("/v1/slideshow/next"))
        assertTrue(path.contains("position=2")) // aimed one before landing position 3
    }

    @Test
    fun rapidPrevPressesCoalesceAndWrapIntoOneLandingFetch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0) // window holds only slide 0
        server.enqueue(slide(3))
        val requestsBefore = server.requestCount

        // Two presses back from 0 wrap to position 3 of 5, in one fetch.
        viewModel.prev()
        viewModel.prev()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(3L, viewModel.state.value.slide!!.position)
        assertEquals(requestsBefore + 1, server.requestCount)
        assertTrue(server.takeRequest().path!!.contains("position=2"))
    }

    @Test
    fun resumeWhileLoadingDoesNotStartTheCountdown() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = startAt(0)
        server.enqueue(slide(1))
        server.enqueue(slide(2))
        viewModel.next()
        runCurrent()

        // Slide 1 has not rendered when the slideshow is paused and resumed.
        viewModel.togglePlay()
        viewModel.togglePlay()
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(1L, viewModel.state.value.slide!!.position)
    }

    @Test
    fun prefetchUrlsOnlyEnqueuesImageUrlsNeverVideoUrls() {
        val api = LumenApi(server.url("/"), directOkHttpClient())
        val entries = listOf(
            PeekEntry(
                position = 0,
                item = SlideItem(
                    id = 1,
                    taken_at = 1,
                    tz_offset = 0,
                    image_url = "/v1/media/1/image?size=1080p",
                    kind = "photo",
                ),
            ),
            PeekEntry(
                position = 1,
                item = SlideItem(
                    id = 2,
                    taken_at = 2,
                    tz_offset = 0,
                    image_url = "/v1/media/2/image?size=1080p",
                    kind = "video",
                    video_url = "/v1/media/2/video",
                ),
            ),
            PeekEntry(
                position = 2,
                item = SlideItem(
                    id = 3,
                    taken_at = 3,
                    tz_offset = 0,
                    image_url = "/v1/media/3/image?size=1080p",
                    kind = "other",
                    video_url = "/v1/media/3/video",
                ),
            ),
            PeekEntry(
                position = 3,
                item = SlideItem(
                    id = 4,
                    taken_at = 4,
                    tz_offset = 0,
                    image_url = "/v1/media/4/image?size=1080p",
                    kind = "future_kind",
                    video_url = "/v1/media/4/video",
                ),
            ),
        )

        val urls = prefetchUrls(entries, api)
        assertEquals(
            listOf(
                api.resolve("/v1/media/1/image?size=1080p"),
                api.resolve("/v1/media/2/image?size=1080p"),
                api.resolve("/v1/media/3/image?size=1080p"),
                api.resolve("/v1/media/4/image?size=1080p"),
            ),
            urls,
        )
        assertTrue(urls.none { it.contains("/video") })
    }

    @Test
    fun prefetchesOutsideWindowAreDisposedOnNavigation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val tracker = PrefetchTracker()
        val disposed = mutableListOf<Long>()
        val api = LumenApi(server.url("/"), directOkHttpClient())
        val viewModel = SlideshowViewModel(
            api,
            store,
            startPosition = 15,
            io = Dispatchers.Main,
            prefetch = { entries ->
                entries.forEach { tracker.track(it.position) { disposed.add(it.position) } }
            },
            cancelPrefetch = tracker::cancelOutside,
        )
        server.enqueue(me())
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"position":15,"total":30,
                      |"item":{"id":15,"taken_at":1,"tz_offset":0,
                      |"image_url":"/v1/media/15/image?size=1080p"}}""".trimMargin(),
                ),
        )
        server.enqueue(peek((16L..23L).toList(), total = 30))
        server.enqueue(peek((7L..14L).toList(), total = 30))
        viewModel.start()
        runCurrent()
        assertEquals(15L, viewModel.state.value.slide!!.position)
        viewModel.onImageRendered()
        runCurrent()

        // Walk to 23, render (fills 24.. and trims the window), step once more.
        repeat(8) { viewModel.next() }
        assertEquals(23L, viewModel.state.value.slide!!.position)
        server.enqueue(peek(listOf(24L, 25L, 26L, 27L, 28L, 29L, 0L, 1L), total = 30))
        viewModel.onImageRendered()
        runCurrent()
        viewModel.next()

        assertEquals((7L..14L).toSet(), disposed.toSet())
    }

    @Test
    fun videoResumePersistsAcrossRestartAndClearsOnEnd() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setVideoResumeMs(0L, 12_000L)
        server.enqueue(me())
        server.enqueue(videoSlide(0))
        val viewModel = vm()
        viewModel.start()
        runCurrent()
        // A persisted position is where the video starts (restart-resume).
        assertEquals(12_000L, viewModel.state.value.videoResumeMs)

        // The player reports where it left off on release; that persists.
        viewModel.onVideoPosition(0L, 42_000L)
        runCurrent()
        assertEquals(42_000L, store.videoResumeMs(0L))

        // Ending clears it, so the video starts over next time.
        server.enqueue(videoSlide(1))
        viewModel.onVideoEnded()
        runCurrent()
        assertEquals(0L, store.videoResumeMs(0L))
        assertEquals(0L, viewModel.state.value.videoResumeMs)
        assertEquals(1L, viewModel.state.value.slide!!.position)

        // A late report from the previous slide cannot resurrect it.
        viewModel.onVideoPosition(0L, 99_000L)
        runCurrent()
        assertEquals(0L, store.videoResumeMs(0L))
    }
}
