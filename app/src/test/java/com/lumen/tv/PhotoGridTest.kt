package com.lumen.tv

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import com.lumen.tv.data.SlideItem
import com.lumen.tv.ui.PhotoGridViewModel
import com.lumen.tv.ui.SlideshowViewModel
import com.lumen.tv.ui.showsVideoBadge
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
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
 * Photo grid pages through `peek` (8 per call) in slideshow order, stops at
 * `total`, never duplicates a wrapped position, and the slideshow opens on
 * the picked position.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PhotoGridTest {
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
            File(tmp.root, "grid-${System.nanoTime()}.preferences_pb")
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

    private fun entry(p: Long) =
        """{"position":$p,"item":{"id":$p,"taken_at":1,"tz_offset":0,""" +
            """"image_url":"/v1/media/$p/image?size=720p"}}"""

    private fun page(total: Long, vararg positions: Long) = MockResponse().setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .setBody("""{"total":$total,"items":[${positions.joinToString(",") { entry(it) }}]}""")

    private fun json(body: String) = MockResponse().setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .setBody(body)

    private fun api() = LumenApi(server.url("/"), directOkHttpClient())

    private fun grid(albumId: Long? = null) = PhotoGridViewModel(
        api(),
        store,
        albumId,
        io = Dispatchers.Main,
        onUnauthorized = { unauthorized = true },
    )

    private fun paths(count: Int): List<String> = List(count) { server.takeRequest().path ?: "" }

    private fun eight(from: Long): LongArray = LongArray(8) { from + it }

    @Test
    fun loadsWholeAlbumInPagesOfEight() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(page(20, *eight(0)))
        server.enqueue(page(20, *eight(8)))
        server.enqueue(page(20, 16, 17, 18, 19))
        val vm = grid(albumId = 7)
        vm.start()
        runCurrent()

        val s = vm.state.value
        assertEquals((0L..19L).toList(), s.entries.map { it.position })
        assertEquals(20L, s.total)
        assertTrue(s.exhausted)
        assertFalse(s.loading)
        assertFalse(s.reconnecting)
        assertNull(s.error)
        assertEquals(
            listOf(
                "/v1/slideshow/peek?size=720p&album_id=7&n=8",
                "/v1/slideshow/peek?size=720p&position=7&album_id=7&n=8",
                "/v1/slideshow/peek?size=720p&position=15&album_id=7&n=8",
            ),
            paths(3),
        )
    }

    @Test
    fun scrollingPastLoadedPagesFetchesMore() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        repeat(4) { server.enqueue(page(40, *eight(it * 8L))) }
        server.enqueue(page(40, 32, 33, 34, 35, 36, 37, 38, 39))
        val vm = grid()
        vm.start()
        runCurrent()

        assertEquals(32, vm.state.value.entries.size)
        assertFalse(vm.state.value.exhausted)
        assertEquals(4, server.requestCount)

        vm.requestMore()
        runCurrent()

        assertEquals(40, vm.state.value.entries.size)
        assertTrue(vm.state.value.exhausted)
        assertEquals("/v1/slideshow/peek?size=720p&position=31&n=8", paths(5)[4])
    }

    @Test
    fun wrappedPageDoesNotDuplicateLoadedPositions() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // A sync shrank the album mid-paging: the next page wraps onto the start.
        server.enqueue(page(20, *eight(0)))
        server.enqueue(page(20, *eight(8)))
        server.enqueue(page(20, 19, 0, 1))
        server.enqueue(page(20))
        val vm = grid()
        vm.start()
        runCurrent()

        val positions = vm.state.value.entries.map { it.position }
        assertEquals((0L..15L).toList() + 19L, positions)
        assertEquals(positions.size, positions.toSet().size)
        assertTrue(vm.state.value.exhausted)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun unauthorizedSignsOutAndStopsPaging() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setPairing("tok", 1L, "T")
        var tokenAtCallback: String? = "unset"
        server.enqueue(
            MockResponse().setResponseCode(401)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"error":{"code":"unauthorized"}}"""),
        )
        val vm = PhotoGridViewModel(
            api(),
            store,
            null,
            io = Dispatchers.Main,
            onUnauthorized = {
                unauthorized = true
                tokenAtCallback = store.cachedToken
            },
        )
        vm.start()
        runCurrent()

        assertTrue(unauthorized)
        assertNull(tokenAtCallback)
        assertNull(store.cachedToken)
        assertNull(store.session.first().deviceToken)
        assertTrue(vm.state.value.entries.isEmpty())
        assertFalse(vm.state.value.reconnecting)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun slideshowOpensOnThePickedPosition() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val me = json("""{"device_id":1,"device_name":"T","accounts":[],"item_count":5}""")
        fun slide(pos: Long) = json(
            """{"position":$pos,"total":5,"item":{"id":$pos,"taken_at":1,"tz_offset":0,""" +
                """"image_url":"/v1/media/$pos/image?size=1080p"}}""",
        )

        server.enqueue(me)
        server.enqueue(slide(4))
        val picked = SlideshowViewModel(
            api(),
            store,
            albumId = 2,
            startPosition = 5,
            io = Dispatchers.Main,
            onUnauthorized = {},
        )
        picked.start()
        runCurrent()
        assertEquals(4L, picked.state.value.slide?.position)
        assertEquals("/v1/me", server.takeRequest().path)
        assertEquals(
            "/v1/slideshow/next?size=1080p&position=4&album_id=2",
            server.takeRequest().path,
        )

        // Position 0 is the first photo: no `position` (the server starts at 0).
        server.enqueue(me)
        server.enqueue(slide(0))
        val first = SlideshowViewModel(
            api(),
            store,
            albumId = 2,
            startPosition = 0,
            io = Dispatchers.Main,
            onUnauthorized = {},
        )
        first.start()
        runCurrent()
        assertEquals(0L, first.state.value.slide?.position)
        server.takeRequest()
        assertEquals("/v1/slideshow/next?size=1080p&album_id=2", server.takeRequest().path)
    }

    @Test
    fun videoBadgeShownOnlyForVideoKind() {
        fun item(kind: String) = SlideItem(
            id = 1L,
            taken_at = 1L,
            tz_offset = 0L,
            image_url = "/v1/media/1/image?size=720p",
            kind = kind,
        )

        assertTrue(showsVideoBadge(item("video")))
        assertFalse(showsVideoBadge(item("photo")))
        assertFalse(showsVideoBadge(item("other")))
        assertFalse(showsVideoBadge(item("live_photo")))
    }
}
