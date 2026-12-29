package com.lumen.tv

import com.lumen.tv.data.ApiErrorCode
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.HttpClient
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.LumenJson
import com.lumen.tv.data.MAX_HEALTH_RESPONSE_BYTES
import com.lumen.tv.data.MAX_JSON_RESPONSE_BYTES
import com.lumen.tv.data.Me
import com.lumen.tv.data.MediaKind
import com.lumen.tv.data.PairPoll
import com.lumen.tv.data.PairPollRequest
import com.lumen.tv.data.PairStart
import com.lumen.tv.data.Peek
import com.lumen.tv.data.ResponseTooLargeException
import com.lumen.tv.data.Slide
import com.lumen.tv.data.mediaKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Golden server-contract tests (no live server): exact wire names for
 * pairing, polling, `me`, slideshow, and peek calls, plus the error
 * envelope. Branching is on `code`, never on HTTP status.
 */
class LumenApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: LumenApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = LumenApi(server.url("/"), OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun json(body: String, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code)
            .addHeader("Content-Type", "application/json")
            .setBody(body)

    @Test
    fun pairStartParsesWireNames() = runBlocking {
        server.enqueue(
            json(
                """{"device_code":"dc-1","user_code":"ABCD-EFGH","verify_url":"http://h/pair",
                   |"expires_in":600,"interval":5}""".trimMargin(),
            ),
        )
        val res = api.startPair()
        val start = (res as ApiResult.Ok<PairStart>).value
        assertEquals("ABCD-EFGH", start.user_code)
        assertEquals(600, start.expires_in)
        assertEquals(5, start.interval)
        val req = server.takeRequest()
        assertEquals("/v1/pair", req.path)
        assertEquals("{}", req.body.readUtf8())
    }

    @Test
    fun pollPendingThenApproved() = runBlocking {
        server.enqueue(json("""{"status":"pending","interval":5}"""))
        server.enqueue(
            json(
                """{"status":"approved","device_id":7,"device_name":"Den TV",
                   |"device_token":"tok-1"}""".trimMargin(),
            ),
        )
        val pending = (api.pollPair("dc-1") as ApiResult.Ok<PairPoll>).value
        assertTrue(pending is PairPoll.Pending)
        assertEquals(5, (pending as PairPoll.Pending).interval)
        val approved = (api.pollPair("dc-1") as ApiResult.Ok<PairPoll>).value
        assertTrue(approved is PairPoll.Approved)
        val req = server.takeRequest()
        assertEquals("/v1/pair/poll", req.path)
        assertEquals("""{"device_code":"dc-1"}""", req.body.readUtf8())
    }

    @Test
    fun pollPairEscapesControlCharactersViaKotlinxSerialization() = runBlocking {
        server.enqueue(json("""{"status":"pending","interval":5}"""))
        val trickyCode = "a\"b\\c\nd\re\tf\u0000\u001f"
        val res = api.pollPair(trickyCode)
        assertTrue(res is ApiResult.Ok)
        val req = server.takeRequest()
        val decoded = LumenJson.decodeFromString<PairPollRequest>(req.body.readUtf8())
        assertEquals(trickyCode, decoded.device_code)
    }

    @Test
    fun emptyDeviceCodeNeverSent() = runBlocking {
        val res = api.pollPair("")
        assertTrue(res is ApiResult.Http)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun nextParsesSlideWithQuery() = runBlocking {
        server.enqueue(
            json(
                """{"position":4,"total":9,"item":{"id":3,"taken_at":1700000000000,
                   |"tz_offset":-18000000,"image_url":"/v1/media/3/image?size=1080p"}}""".trimMargin(),
            ),
        )
        val res = api.slideNext(4)
        val slide = (res as ApiResult.Ok<Slide>).value
        assertEquals(4, slide.position)
        assertEquals("/v1/media/3/image?size=1080p", slide.item.image_url)
        val path = server.takeRequest().path!!
        assertTrue(path.startsWith("/v1/slideshow/next?"))
        assertTrue(path.contains("position=4"))
        assertTrue(path.contains("size=1080p"))
    }

    @Test
    fun slideItemDecodesVideoPhotoAndLegacy() = runBlocking {
        // (a) Video item with kind=video and video_url.
        server.enqueue(
            json(
                """{"position":0,"total":3,"item":{"id":10,"kind":"video","taken_at":1700000000000,
                   |"tz_offset":0,"image_url":"/v1/media/10/image?size=1080p",
                   |"video_url":"/v1/media/10/video"}}""".trimMargin(),
            ),
        )
        // (b) Photo item without video_url.
        server.enqueue(
            json(
                """{"position":1,"total":3,"item":{"id":11,"kind":"photo","taken_at":1700000000000,
                   |"tz_offset":0,"image_url":"/v1/media/11/image?size=1080p"}}""".trimMargin(),
            ),
        )
        // (c) Legacy payload with neither kind nor video_url.
        server.enqueue(
            json(
                """{"position":2,"total":3,"item":{"id":12,"taken_at":1700000000000,
                   |"tz_offset":0,"image_url":"/v1/media/12/image?size=1080p"}}""".trimMargin(),
            ),
        )

        val video = (api.slideNext(0) as ApiResult.Ok<Slide>).value.item
        assertEquals("video", video.kind)
        assertEquals(MediaKind.Video, video.mediaKind())
        assertEquals("/v1/media/10/video", video.video_url)

        val photo = (api.slideNext(1) as ApiResult.Ok<Slide>).value.item
        assertEquals("photo", photo.kind)
        assertEquals(MediaKind.Photo, photo.mediaKind())
        assertNull(photo.video_url)

        val legacy = (api.slideNext(2) as ApiResult.Ok<Slide>).value.item
        assertEquals("photo", legacy.kind)
        assertEquals(MediaKind.Photo, legacy.mediaKind())
        assertNull(legacy.video_url)
    }

    @Test
    fun nullPositionOmitsParam() = runBlocking {
        server.enqueue(json("""{"position":0,"total":1,"item":{"id":1,"taken_at":1,"tz_offset":0,"image_url":"/x"}}"""))
        api.slideNext(null)
        assertTrue(!server.takeRequest().path!!.contains("position="))
    }

    @Test
    fun rateLimitedSurfacesRetryAfter() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(429)
                .addHeader("Retry-After", "7")
                .addHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"code\":\"rate_limited\",\"message\":\"slow down\"}}"),
        )
        val res = api.startPair()
        val http = res as ApiResult.Http
        assertTrue(http.code is ApiErrorCode.RateLimited)
        assertEquals(7L, http.retryAfterSecs)
    }

    @Test
    fun meWithSyncingAndUnknownField() = runBlocking {
        server.enqueue(
            json(
                """{"device_id":1,"device_name":"T","item_count":10,"future_top":1,
                   |"accounts":[{"id":2,"provider":"google","status":"syncing","future":true}]}""".trimMargin(),
            ),
        )
        val me = (api.me() as ApiResult.Ok<Me>).value
        assertEquals(10, me.item_count)
        assertEquals("syncing", me.accounts.single().status)
    }

    @Test
    fun unknownErrorCodeMapsToUnknown() = runBlocking {
        server.enqueue(
            json("""{"error":{"code":"teapot_future","message":"x"}}""", code = 418),
        )
        val res = api.me()
        val http = res as ApiResult.Http
        assertEquals(ApiErrorCode.Unknown("teapot_future"), http.code)
    }

    @Test
    fun syncTokenRejectedErrorCodeParses() = runBlocking {
        server.enqueue(
            json("""{"error":{"code":"sync_token_rejected","message":"upstream rejected"}}""", code = 502),
        )
        val res = api.me()
        val http = res as ApiResult.Http
        assertTrue(http.code is ApiErrorCode.SyncTokenRejected)
        assertEquals(502, http.status)
    }

    @Test
    fun unauthorizedWithoutEnvelope() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val res = api.me()
        val http = res as ApiResult.Http
        assertTrue(http.code is ApiErrorCode.Unauthorized)
    }

    @Test
    fun albumsParsesWireNames() = runBlocking {
        server.enqueue(
            json(
                """{"albums":[{"id":7,"account_id":2,"title":"Holidays","item_count":12,
                   |"provider_item_count":15,"cover_image_url":"/v1/media/3/image?size=720p","created_at":1700000000000,"future":1},
                   |{"id":8,"account_id":2,"title":null,"item_count":0,"provider_item_count":0,"cover_image_url":null}]}""".trimMargin(),
            ),
        )
        val albums = (api.albums() as ApiResult.Ok<com.lumen.tv.data.Albums>).value.albums
        assertEquals(2, albums.size)
        assertEquals("Holidays", albums[0].title)
        assertEquals(12L, albums[0].item_count)
        assertEquals("/v1/media/3/image?size=720p", albums[0].cover_image_url)
        assertEquals(1700000000000L, albums[0].created_at)
        assertNull(albums[1].title)
        // Older servers omit created_at: defaults to 0 instead of failing decode.
        assertEquals(0L, albums[1].created_at)
        assertEquals("/v1/albums", server.takeRequest().path)
    }

    @Test
    fun slideNextWithAlbumSendsAlbumId() = runBlocking {
        server.enqueue(json("""{"position":0,"total":1,"item":{"id":1,"taken_at":1,"tz_offset":0,"image_url":"/x"}}"""))
        api.slideNext(null, albumId = 7)
        val path = server.takeRequest().path!!
        assertTrue(path.contains("album_id=7"))
        assertTrue(!path.contains("position="))
    }

    @Test
    fun peekClampsN() = runBlocking {
        server.enqueue(json("""{"total":5,"items":[]}"""))
        api.peek(3, n = 99)
        val path = server.takeRequest().path!!
        assertTrue(path.contains("n=8"))
        assertTrue(!path.contains("album_id"))
    }

    @Test
    fun healthRequiresExactJsonStatusOk() = runBlocking {
        server.enqueue(json("""{"status":"ok"}"""))
        assertTrue(api.health() is ApiResult.Ok)

        server.enqueue(json("""{"status":"ok","version":"1.2.3"}"""))
        assertTrue(api.health() is ApiResult.Ok)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""<html><body>"ok"</body></html>"""))
        assertTrue(api.health() is ApiResult.Http)

        server.enqueue(json("""{"message":"ok"}"""))
        assertTrue(api.health() is ApiResult.Http)

        server.enqueue(json("""{"status":"degraded"}"""))
        assertTrue(api.health() is ApiResult.Http)
    }

    @Test
    fun oversizedResponsesAreRejectedWithoutOom() = runBlocking {
        val oversizedHealth = "a".repeat((MAX_HEALTH_RESPONSE_BYTES + 1).toInt())
        server.enqueue(MockResponse().setResponseCode(200).setBody(oversizedHealth))
        val healthRes = api.health()
        assertTrue(healthRes is ApiResult.Network)
        assertTrue((healthRes as ApiResult.Network).error is ResponseTooLargeException)

        // Chunked response without Content-Length exceeding MAX_HEALTH_RESPONSE_BYTES.
        val chunkedHealth = MockResponse()
            .setResponseCode(200)
            .setChunkedBody(Buffer().writeUtf8(oversizedHealth), 4096)
        server.enqueue(chunkedHealth)
        val chunkedRes = api.health()
        assertTrue(chunkedRes is ApiResult.Network)
        assertTrue((chunkedRes as ApiResult.Network).error is ResponseTooLargeException)

        // Oversized JSON response exceeding MAX_JSON_RESPONSE_BYTES.
        val oversizedJson = "x".repeat((MAX_JSON_RESPONSE_BYTES + 1).toInt())
        server.enqueue(MockResponse().setResponseCode(200).setBody(oversizedJson))
        val jsonRes = api.me()
        assertTrue(jsonRes is ApiResult.Network)
        assertTrue((jsonRes as ApiResult.Network).error is ResponseTooLargeException)
    }

    @Test
    fun coroutineCancellationCancelsInFlightOkHttpCall() = runBlocking {
        // Server accepts the request but never sends a response.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val cancelled = CountDownLatch(1)
        val startMs = System.nanoTime()

        val job = launch(Dispatchers.IO) {
            try {
                api.me()
            } catch (e: CancellationException) {
                cancelled.countDown()
                throw e
            }
        }

        // Wait until the server actually receives the HTTP request.
        assertEquals("/v1/me", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        job.cancel()
        job.join()

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startMs)
        assertTrue("Expected coroutine to cancel", cancelled.await(2, TimeUnit.SECONDS))
        assertTrue("Expected fast cancellation (<5s), took ${elapsedMs}ms", elapsedMs < 5_000)
    }

    @Test
    fun resolveJoinsBase() {
        assertEquals(
            server.url("/v1/media/3/image?size=1080p").toString(),
            api.resolve("/v1/media/3/image?size=1080p"),
        )
        assertEquals(
            server.url("/v1/media/3/video").toString(),
            api.resolve("/v1/media/3/video"),
        )
    }

    @Test
    fun resolveRejectsAbsoluteCrossOriginAndNonMediaUrls() {
        assertNull(api.resolve("http://attacker.example/v1/media/3/image"))
        assertNull(api.resolve("https://attacker.example/v1/media/3/image"))
        assertNull(api.resolve("//attacker.example/v1/media/3/image"))
        assertNull(api.resolve("https://attacker.example/v1/media/3/video"))
        assertNull(api.resolve("//attacker.example/v1/media/3/video"))
        assertNull(api.resolve("https://r1---sn-example.googlevideo.com/videoplayback"))
        assertNull(api.resolve("/v1/media/../../v1/me"))
        assertNull(api.resolve("/v1/me"))
        assertNull(api.resolve("v1/media/3/image"))
        assertNull(api.resolve(""))
        assertNull(api.resolve("${server.url("/v1/media/3/image")}"))
        assertNull(api.resolve("${server.url("/v1/media/3/video")}"))
    }

    @Test
    fun normalizeBaseUrl() {
        assertEquals("http://192.168.1.50:8080/", LumenApi.normalizeBaseUrl("http://192.168.1.50:8080/")!!.toString())
        assertEquals("https://host:8080/", LumenApi.normalizeBaseUrl("https://host:8080")!!.toString())
        assertEquals("https://lumen.local/", LumenApi.normalizeBaseUrl("  https://lumen.local/  ")!!.toString())
        assertNull(LumenApi.normalizeBaseUrl("ftp://host:8080"))
        assertNull(LumenApi.normalizeBaseUrl("not a url"))
        assertNull(LumenApi.normalizeBaseUrl(""))
        assertEquals("http://h:8080/", LumenApi.normalizeBaseUrl("  http://h:8080  ")!!.toString())
        assertEquals("http://192.168.1.50:8080/", LumenApi.normalizeBaseUrl("192.168.1.50:8080")!!.toString())
        assertNull(LumenApi.normalizeBaseUrl("http://admin:hunter2@192.168.1.5:8080"))
        assertNull(LumenApi.normalizeBaseUrl("http://host/lumen"))
        assertNull(LumenApi.normalizeBaseUrl("host:8080?a=b"))
    }

    @Test
    fun authHeaderOnlyOnTvApi() {
        assertTrue(HttpClient.needsAuth("/v1/me"))
        assertTrue(HttpClient.needsAuth("/v1/media/1/image"))
        assertFalse(HttpClient.needsAuth("/v1/pair"))
        assertFalse(HttpClient.needsAuth("/v1/pair/poll"))
        assertFalse(HttpClient.needsAuth("/healthz"))

        val origin = "http://192.168.1.50:8080/".toHttpUrl()
        assertTrue(HttpClient.shouldAttachAuth("http://192.168.1.50:8080/v1/me".toHttpUrl(), origin))
        assertTrue(HttpClient.shouldAttachAuth("http://192.168.1.50:8080/v1/media/1/image".toHttpUrl(), origin))
        assertFalse(HttpClient.shouldAttachAuth("http://192.168.1.50:8080/v1/pair".toHttpUrl(), origin))
        assertFalse(HttpClient.shouldAttachAuth("http://192.168.1.50:9090/v1/me".toHttpUrl(), origin))
        assertFalse(HttpClient.shouldAttachAuth("http://attacker.example:8080/v1/me".toHttpUrl(), origin))
        assertFalse(HttpClient.shouldAttachAuth("https://192.168.1.50:8080/v1/me".toHttpUrl(), origin))
    }

    @Test
    fun authInterceptorNeverSendsTokenToOtherOrigin() {
        val otherServer = MockWebServer()
        otherServer.start()
        try {
            val http = HttpClient(
                tokenSnapshot = { "secret-tok" },
                serverOriginSnapshot = { server.url("/") },
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            otherServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            otherServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

            http.client.newCall(Request.Builder().url(server.url("/v1/me")).build()).execute().close()
            http.client.newCall(Request.Builder().url(server.url("/v1/pair")).build()).execute().close()
            http.client.newCall(Request.Builder().url(otherServer.url("/v1/me")).build()).execute().close()
            http.client.newCall(Request.Builder().url(otherServer.url("/v1/media/1/image")).build()).execute().close()

            assertEquals("Bearer secret-tok", server.takeRequest().getHeader("Authorization"))
            assertNull(server.takeRequest().getHeader("Authorization"))
            assertNull(otherServer.takeRequest().getHeader("Authorization"))
            assertNull(otherServer.takeRequest().getHeader("Authorization"))

            // Derived clientForOrigin scopes strictly to the confirmed target origin.
            val migrationClient = http.clientForOrigin(otherServer.url("/"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            otherServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

            migrationClient.newCall(Request.Builder().url(server.url("/v1/me")).build()).execute().close()
            migrationClient.newCall(Request.Builder().url(otherServer.url("/v1/me")).build()).execute().close()

            assertNull(server.takeRequest().getHeader("Authorization"))
            assertEquals("Bearer secret-tok", otherServer.takeRequest().getHeader("Authorization"))
        } finally {
            otherServer.shutdown()
        }
    }

    @Test
    fun authInterceptorOmitsTokenWhenOriginUnknown() {
        val http = HttpClient(
            tokenSnapshot = { "secret-tok" },
            serverOriginSnapshot = { null },
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        http.client.newCall(Request.Builder().url(server.url("/v1/me")).build()).execute().close()
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun videoClientAllowsSlowReadsAndKeepsSameOriginAuth() {
        val otherServer = MockWebServer()
        otherServer.start()
        try {
            val http = HttpClient(
                tokenSnapshot = { "secret-tok" },
                serverOriginSnapshot = { server.url("/") },
            )
            assertEquals(30_000, http.client.readTimeoutMillis)
            assertEquals(60_000, http.videoClient.readTimeoutMillis)
            assertEquals(http.client.interceptors.size, http.videoClient.interceptors.size)

            server.enqueue(MockResponse().setResponseCode(200))
            otherServer.enqueue(MockResponse().setResponseCode(200))

            http.videoClient.newCall(Request.Builder().url(server.url("/v1/media/3/video")).build()).execute().close()
            http.videoClient.newCall(Request.Builder().url(otherServer.url("/v1/media/3/video")).build()).execute().close()

            assertEquals("Bearer secret-tok", server.takeRequest().getHeader("Authorization"))
            assertNull(otherServer.takeRequest().getHeader("Authorization"))
        } finally {
            otherServer.shutdown()
        }
    }

}
