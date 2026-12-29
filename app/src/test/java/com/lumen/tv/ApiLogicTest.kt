package com.lumen.tv

import com.lumen.tv.data.AccountStatus
import com.lumen.tv.data.ApiErrorCode
import com.lumen.tv.data.ApiResult
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.MeAccount
import com.lumen.tv.data.MediaKind
import com.lumen.tv.data.SlideItem
import com.lumen.tv.data.accountStatus
import com.lumen.tv.data.captureTime
import com.lumen.tv.data.isTransient
import com.lumen.tv.data.mediaKind
import com.lumen.tv.discovery.LumenNsdDiscovery
import com.lumen.tv.discovery.ResolveQueue
import com.lumen.tv.discovery.matchesLumenServiceType
import com.lumen.tv.discovery.selectBestHost
import com.lumen.tv.ui.CenterKeyAction
import com.lumen.tv.ui.CenterKeyTracker
import com.lumen.tv.ui.approvalUrl
import com.lumen.tv.ui.formatCountdown
import com.lumen.tv.data.clampRetryAfterSecs
import com.lumen.tv.data.reconnectDelayMs
import com.lumen.tv.data.retryDelayMs
import com.lumen.tv.ui.pollDelayMs
import com.lumen.tv.ui.supports4k
import com.lumen.tv.ui.verifyDisplayUrl
import java.io.IOException
import java.net.InetAddress
import java.util.TimeZone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests: no Android framework, no network. */
class ApiLogicTest {
    @Test
    fun errorCodesRoundTrip() {
        assertTrue(ApiErrorCode.fromWire("needs_relink") is ApiErrorCode.NeedsRelink)
        assertTrue(ApiErrorCode.fromWire("sync_conflict") is ApiErrorCode.SyncConflict)
        assertTrue(ApiErrorCode.fromWire("cache_locked") is ApiErrorCode.CacheLocked)
        assertTrue(ApiErrorCode.fromWire("pairing_already_approved") is ApiErrorCode.PairingAlreadyApproved)
        assertTrue(ApiErrorCode.fromWire("forbidden") is ApiErrorCode.Forbidden)
        assertTrue(ApiErrorCode.fromWire("cancelled") is ApiErrorCode.Cancelled)
        assertTrue(ApiErrorCode.fromWire("sync_token_rejected") is ApiErrorCode.SyncTokenRejected)
        assertTrue(ApiResult.Http(ApiErrorCode.Cancelled, 503).isTransient())
        assertTrue(ApiResult.Http(ApiErrorCode.SyncTokenRejected, 502).isTransient())
        assertEquals(ApiErrorCode.Unknown("zzz"), ApiErrorCode.fromWire("zzz"))
    }

    @Test
    fun transienceKeepsSlideshowAlive() {
        assertTrue(ApiResult.Network(IOException()).isTransient())
        assertTrue(ApiResult.Http(ApiErrorCode.UpstreamError, 502).isTransient())
        assertTrue(ApiResult.Http(ApiErrorCode.RateLimited, 429).isTransient())
        assertTrue(ApiResult.Http(ApiErrorCode.SyncConflict, 409).isTransient())
        assertFalse(ApiResult.Http(ApiErrorCode.Unknown("x"), 418).isTransient())
        assertFalse(ApiResult.Http(ApiErrorCode.NeedsRelink, 409).isTransient())
        assertFalse(ApiResult.Http(ApiErrorCode.NotFound, 404).isTransient())
        assertFalse(ApiResult.Http(ApiErrorCode.Unauthorized, 401).isTransient())
    }

    @Test
    fun accountStatusMapping() {
        assertEquals(AccountStatus.Syncing, MeAccount(1, "google", null, "syncing").accountStatus())
        assertEquals(AccountStatus.Ok, MeAccount(1, "google", "a@b.c", "ok").accountStatus())
        assertEquals(AccountStatus.NeedsRelink, MeAccount(1, "g", null, "needs_relink").accountStatus())
        assertEquals(AccountStatus.Unknown, MeAccount(1, "g", null, "future").accountStatus())
    }

    @Test
    fun mediaKindMapping() {
        fun item(kind: String) = SlideItem(id = 1, taken_at = 0, tz_offset = 0, image_url = "/x", kind = kind)
        assertEquals(MediaKind.Photo, item("photo").mediaKind())
        assertEquals(MediaKind.Video, item("video").mediaKind())
        assertEquals(MediaKind.Other, item("other").mediaKind())
        assertEquals(MediaKind.Unknown, item("live_photo").mediaKind())
    }

    @Test
    fun pollCadenceAddsSlackAfterResponse() {
        assertEquals(5_500L, pollDelayMs(5))
        assertEquals(7_500L, pollDelayMs(5, 7))
        assertEquals(500L, pollDelayMs(0))
    }

    @Test
    fun countdownFormat() {
        assertEquals("10:00", formatCountdown(600))
        assertEquals("00:07", formatCountdown(7))
        assertEquals("00:00", formatCountdown(-3))
    }

    @Test
    fun approvalUrlValidationAndEncoding() {
        // Relative path resolves against serverUrl.
        assertEquals(
            "http://h:8080/pair?code=AB-CD",
            approvalUrl("/pair", "http://h:8080", "AB-CD"),
        )
        assertEquals(
            "https://lumen.home/pair?code=AB-CD",
            approvalUrl("/pair", "https://lumen.home", "AB-CD"),
        )
        // Same-host absolute URL is accepted.
        assertEquals(
            "http://h:8080/pair?code=AB-CD",
            approvalUrl("http://h:8080/pair", "http://h:8080", "AB-CD"),
        )
        // HTTPS serverUrl upgrades http:// verifyUrl on the same host without downgrading to HTTP.
        assertEquals(
            "https://lumen.home/pair?code=AB-CD",
            approvalUrl("http://lumen.home/pair", "https://lumen.home", "AB-CD"),
        )
        assertEquals(
            "https://lumen.home:8443/pair?code=AB-CD",
            approvalUrl("http://lumen.home/pair", "https://lumen.home:8443", "AB-CD"),
        )
        // Cross-origin, protocol-relative, non-HTTP(S), and userinfo URLs fall back to serverUrl/pair.
        assertEquals(
            "http://other:1/pair?code=AB-CD",
            approvalUrl("http://h:8080/pair", "http://other:1", "AB-CD"),
        )
        assertEquals(
            "https://lumen.home/pair?code=AB-CD",
            approvalUrl("https://evil.example/pair", "https://lumen.home", "AB-CD"),
        )
        assertEquals(
            "https://lumen.home/pair?code=AB-CD",
            approvalUrl("//evil.example/pair", "https://lumen.home", "AB-CD"),
        )
        assertEquals(
            "http://h:8080/pair?code=AB-CD",
            approvalUrl("javascript:alert(1)", "http://h:8080", "AB-CD"),
        )
        assertEquals(
            "https://lumen.home/pair?code=AB-CD",
            approvalUrl("https://attacker@lumen.home/pair", "https://lumen.home", "AB-CD"),
        )
        // userCode is URL-encoded.
        assertEquals(
            "https://lumen.home/pair?code=A%26B%3DC%20D%2BE",
            approvalUrl("/pair", "https://lumen.home", "A&B=C D+E"),
        )
        // verifyDisplayUrl omits ?code= while preserving the same origin/HTTPS validation.
        assertEquals(
            "http://h:8080/pair",
            verifyDisplayUrl("/pair", "http://h:8080"),
        )
        assertEquals(
            "https://lumen.home/pair",
            verifyDisplayUrl("http://lumen.home/pair", "https://lumen.home"),
        )
        assertEquals(
            "https://lumen.home/pair",
            verifyDisplayUrl("https://evil.example/pair", "https://lumen.home"),
        )
    }

    @Test
    fun backoffCapsAtSixty() {
        assertEquals(5_000L, reconnectDelayMs(0))
        assertEquals(10_000L, reconnectDelayMs(1))
        assertEquals(20_000L, reconnectDelayMs(2))
        assertEquals(60_000L, reconnectDelayMs(3))
        assertEquals(60_000L, reconnectDelayMs(99))
    }

    @Test
    fun retryAfterIsClamped() {
        // Long.MAX_VALUE used to overflow to -1000 ms; 86400 stalled for a day.
        assertEquals(300_000L, retryDelayMs(Long.MAX_VALUE, 0))
        assertEquals(300_000L, retryDelayMs(86_400L, 0))
        assertEquals(300L, clampRetryAfterSecs(Long.MAX_VALUE))
        assertEquals(7_000L, retryDelayMs(7L, 0))
        assertEquals(1_000L, retryDelayMs(0L, 0))
        assertEquals(1_000L, retryDelayMs(-3L, 0))
        assertEquals(5_000L, retryDelayMs(null, 0))
        assertEquals(300_500L, pollDelayMs(Long.MAX_VALUE))
        assertEquals(300_500L, pollDelayMs(5L, Long.MAX_VALUE))
    }

    @Test
    fun captureTimeIgnoresDeviceZone() {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati")) // UTC+14
            // 1700000000000 ms, tz -5h → 2023-11-14 17:13:20 local capture time.
            val t = captureTime(1_700_000_000_000L, -18_000_000L)
            assertEquals(2023, t.year)
            assertEquals(11, t.monthValue)
            assertEquals(14, t.dayOfMonth)
            assertEquals(17, t.hour)
            assertEquals(13, t.minute)
        } finally {
            TimeZone.setDefault(old)
        }
    }

    @Test
    fun captureTimeClampsInvalidTzOffset() {
        // 1700000000000 ms is 2023-11-14 22:13:20 UTC.
        // +18h (max valid ZoneOffset) -> 2023-11-15 16:13:20.
        val maxExpected = captureTime(1_700_000_000_000L, 18L * 3600 * 1000)
        assertEquals(maxExpected, captureTime(1_700_000_000_000L, 25L * 3600 * 1000))
        assertEquals(maxExpected, captureTime(1_700_000_000_000L, Long.MAX_VALUE))

        // -18h (min valid ZoneOffset) -> 2023-11-14 04:13:20.
        val minExpected = captureTime(1_700_000_000_000L, -18L * 3600 * 1000)
        assertEquals(minExpected, captureTime(1_700_000_000_000L, -25L * 3600 * 1000))
        assertEquals(minExpected, captureTime(1_700_000_000_000L, Long.MIN_VALUE))
    }

    @Test
    fun centerKeyTrackerDistinguishesShortAndLongPress() {
        val tracker = CenterKeyTracker()

        // Orphan key-up (e.g., from previous screen) is ignored and not consumed.
        assertEquals(false to CenterKeyAction.None, tracker.onKeyUp(isCanceled = false))

        // Short press: no action on down, toggle play on up.
        assertEquals(CenterKeyAction.None, tracker.onKeyDown(repeatCount = 0, isLongPress = false))
        assertEquals(true to CenterKeyAction.TogglePlay, tracker.onKeyUp(isCanceled = false))

        // Long press via repeat: open settings once on first repeat, no toggle on up.
        assertEquals(CenterKeyAction.None, tracker.onKeyDown(repeatCount = 0, isLongPress = false))
        assertEquals(CenterKeyAction.OpenSettings, tracker.onKeyDown(repeatCount = 1, isLongPress = false))
        assertEquals(CenterKeyAction.None, tracker.onKeyDown(repeatCount = 2, isLongPress = false))
        assertEquals(true to CenterKeyAction.None, tracker.onKeyUp(isCanceled = false))

        // Canceled press: consumed on up, no toggle play.
        assertEquals(CenterKeyAction.None, tracker.onKeyDown(repeatCount = 0, isLongPress = false))
        assertEquals(true to CenterKeyAction.None, tracker.onKeyUp(isCanceled = true))

        // Reset clears in-flight press.
        assertEquals(CenterKeyAction.None, tracker.onKeyDown(repeatCount = 0, isLongPress = false))
        tracker.reset()
        assertEquals(false to CenterKeyAction.None, tracker.onKeyUp(isCanceled = false))
    }

    @Test
    fun supports4kGate() {
        assertFalse(supports4k(1920))
        assertTrue(supports4k(3840))
        assertTrue(supports4k(4096))
    }

    @Test
    fun candidateUrl() {
        assertEquals("http://192.168.1.5:8080", com.lumen.tv.ui.ServerValidation.candidateUrl("192.168.1.5", 8080))
        assertEquals("http://[::1]:8080", com.lumen.tv.ui.ServerValidation.candidateUrl("::1", 8080))
        assertEquals("http://[fe80::1]:8080", com.lumen.tv.ui.ServerValidation.candidateUrl("fe80::1%wlan0", 8080))
        assertEquals("http://[::1]:8080", com.lumen.tv.ui.ServerValidation.candidateUrl("[::1]", 8080))
        assertEquals("http://[fe80::1]:8080", com.lumen.tv.ui.ServerValidation.candidateUrl("[fe80::1%eth0]", 8080))
        assertEquals(
            "http://[::1]:8080/",
            LumenApi.normalizeBaseUrl(com.lumen.tv.ui.ServerValidation.candidateUrl("::1", 8080))?.toString(),
        )
        assertEquals(
            "http://[fe80::1]:8080/",
            LumenApi.normalizeBaseUrl(com.lumen.tv.ui.ServerValidation.candidateUrl("fe80::1%wlan0", 8080))?.toString(),
        )
        assertTrue(com.lumen.tv.ui.ServerValidation.acceptsHealth(200, """{"status":"ok"}"""))
        assertFalse(com.lumen.tv.ui.ServerValidation.acceptsHealth(503, """{"status":"not_ready"}"""))
        assertFalse(com.lumen.tv.ui.ServerValidation.acceptsHealth(200, """{"status":"nope"}"""))
        assertFalse(com.lumen.tv.ui.ServerValidation.acceptsHealth(200, """<html>"ok"</html>"""))
        assertFalse(com.lumen.tv.ui.ServerValidation.acceptsHealth(200, """{"message":"ok"}"""))
    }

    @Test
    fun httpsFirstProbingAndCleartextDetection() {
        assertEquals(
            listOf("https://192.168.1.5:8080", "http://192.168.1.5:8080"),
            com.lumen.tv.ui.ServerValidation.probeUrls("http://192.168.1.5:8080"),
        )
        // Already-TLS candidates are never downgraded.
        assertEquals(
            listOf("https://192.168.1.5:8080"),
            com.lumen.tv.ui.ServerValidation.probeUrls("https://192.168.1.5:8080"),
        )
        assertTrue(LumenApi.isCleartextUrl("http://192.168.1.5:8080"))
        assertTrue(LumenApi.isCleartextUrl("192.168.1.5:8080"))
        assertFalse(LumenApi.isCleartextUrl("https://192.168.1.5:8080"))
        assertFalse(LumenApi.isCleartextUrl(""))
    }

    @Test
    fun serviceTypeMatchingNormalizesDots() {
        assertTrue(matchesLumenServiceType("_lumen._tcp."))
        assertTrue(matchesLumenServiceType("_lumen._tcp"))
        assertTrue(matchesLumenServiceType("._lumen._tcp"))
        assertTrue(matchesLumenServiceType("._lumen._tcp."))
        assertTrue(matchesLumenServiceType("_LUMEN._TCP."))
        assertFalse(matchesLumenServiceType("_http._tcp."))
        assertFalse(matchesLumenServiceType(null))
    }

    @Test
    fun selectBestHostPrefersIpv4AndStripsScope() {
        val v6LinkLocal = InetAddress.getByName("fe80::1")
        val v6Global = InetAddress.getByName("2001:db8::1")
        val v4 = InetAddress.getByName("192.168.1.50")

        assertEquals("192.168.1.50", selectBestHost(listOf(v6LinkLocal, v6Global, v4)))
        assertEquals("2001:db8:0:0:0:0:0:1", selectBestHost(listOf(v6LinkLocal, v6Global)))
        assertEquals("fe80:0:0:0:0:0:0:1", selectBestHost(listOf(v6LinkLocal)))
        assertEquals(null, selectBestHost(emptyList()))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun resolveQueueSerializes() = runTest {
        val events = mutableListOf<String>()
        val q = ResolveQueue<String>(this) { item ->
            events += "start-$item"
            kotlinx.coroutines.delay(1000)
            events += "end-$item"
        }
        q.enqueue("a")
        q.enqueue("b")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("start-a", "end-a", "start-b", "end-b"), events)
        q.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun resolveQueueHungResolveDoesNotBlockNext() = runTest {
        val events = mutableListOf<String>()
        val q = ResolveQueue<String>(this) { item ->
            if (item == "hung") kotlinx.coroutines.delay(Long.MAX_VALUE) else events += item
        }
        q.enqueue("hung")
        q.enqueue("next")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("next"), events)
        q.close()
    }
}
