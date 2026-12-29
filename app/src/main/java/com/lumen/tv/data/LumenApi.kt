package com.lumen.tv.data

import android.util.Log
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer

private val JsonMediaType = "application/json".toMediaType()

/** Tolerant wire decoding: additive server fields never break the client. */
val LumenJson = Json {
    ignoreUnknownKeys = true
    classDiscriminator = "status"
    explicitNulls = false
}

/** Image/video size tiers the server offers; [wire] is the `size` query value. */
enum class SizeBucket(val wire: String) {
    P720("720p"),
    P1080("1080p"),
    K4("4k"),
    ;

    companion object {
        /** Unknown/absent persisted values fall back to 1080p. */
        fun fromWire(wire: String?): SizeBucket = entries.firstOrNull { it.wire == wire } ?: P1080
    }
}
const val DEFAULT_PEEK_N = 3
const val MAX_PEEK_N = 8
const val MAX_JSON_RESPONSE_BYTES = 2L * 1024 * 1024
const val MAX_HEALTH_RESPONSE_BYTES = 64L * 1024

class ResponseTooLargeException(val maxBytes: Long) :
    IOException("Response body exceeded $maxBytes bytes")

/**
 * Thin OkHttp wrapper over the TV API. Slideshow calls send `album_id`
 * only when an album is picked; omitted, the server defaults to the
 * whole library.
 *
 * Query discipline: only send `position`/`album_id` when non-null, `size` from
 * [SizeBucket], `n` clamped to [MAX_PEEK_N]. Never send unknown keys
 * (`deny_unknown_fields` → 400).
 */
class LumenApi(
    val baseUrl: HttpUrl,
    private val client: OkHttpClient,
) {
    // --- pairing (unauthenticated) ---

    suspend fun startPair(): ApiResult<PairStart> =
        postJson("/v1/pair", "{}")

    suspend fun pollPair(deviceCode: String): ApiResult<PairPoll> {
        if (deviceCode.isEmpty()) {
            return ApiResult.Http(ApiErrorCode.BadRequest, status = 400)
        }
        return postJson("/v1/pair/poll", LumenJson.encodeToString(PairPollRequest(deviceCode)))
    }

    // --- TV API (authenticated via shared-client interceptor) ---

    suspend fun me(): ApiResult<Me> = getJson("/v1/me")

    /**
     * Self-revoke (`DELETE /v1/me`): the server deletes this TV's pairing, so
     * its token stops working at once. 204, no body. Best-effort on sign-out.
     */
    suspend fun deleteMe(): ApiResult<Unit> =
        deleteRaw("/v1/me").flatMap { code, body ->
            if (code == 204) ApiResult.Ok(Unit) else errorResult(code, null, body)
        }

    suspend fun albums(): ApiResult<Albums> = getJson("/v1/albums")

    suspend fun slideNext(position: Long?, size: SizeBucket = SizeBucket.P1080, albumId: Long? = null): ApiResult<Slide> =
        getJson("/v1/slideshow/next", slideParams(position, size, albumId))

    suspend fun slidePrev(position: Long?, size: SizeBucket = SizeBucket.P1080, albumId: Long? = null): ApiResult<Slide> =
        getJson("/v1/slideshow/prev", slideParams(position, size, albumId))
    /**
     * The slide at [position] itself. The API has no get-by-position call:
     * `next` returns the slide *after* the given position, so aim one back.
     * Position null (or 0) starts from the first photo.
     */
    suspend fun slideAt(position: Long?, size: SizeBucket = SizeBucket.P1080, albumId: Long? = null): ApiResult<Slide> =
        if (position == null || position == 0L) slideNext(null, size, albumId)
        else slideNext(position - 1, size, albumId)

    suspend fun peek(position: Long?, n: Int = DEFAULT_PEEK_N, size: SizeBucket = SizeBucket.P1080, albumId: Long? = null): ApiResult<Peek> {
        val params = slideParams(position, size, albumId).toMutableList()
        params += "n" to n.coerceIn(1, MAX_PEEK_N).toString()
        return getJson("/v1/slideshow/peek", params)
    }

    // --- setup validation (unauthenticated) ---

    /** `GET /healthz` must be 200 `{"status":"ok"}`. */
    suspend fun health(): ApiResult<Unit> = getRaw("/healthz", MAX_HEALTH_RESPONSE_BYTES).flatMap { code, body ->
        if (isHealthyResponse(code, body)) ApiResult.Ok(Unit)
        else ApiResult.Http(ApiErrorCode.Unknown("unhealthy"), code)
    }

    /** `GET /readyz`: 200 ready; 503 listed-but-greyed; anything else unusable. */
    suspend fun ready(): ApiResult<Boolean> = getRaw("/readyz", MAX_HEALTH_RESPONSE_BYTES).flatMap { code, _ ->
        when (code) {
            200 -> ApiResult.Ok(true)
            503 -> ApiResult.Ok(false)
            else -> ApiResult.Http(ApiErrorCode.Unknown("not_ready"), code)
        }
    }

    /**
     * Resolve a wire `image_url` (always relative `/v1/media/...`) against [baseUrl].
     * Rejects absolute, protocol-relative, cross-origin, or non-media paths (returns null)
     * so a crafted response can never redirect authenticated image fetches to another host.
     */
    fun resolve(imageUrl: String): String? {
        if (!imageUrl.startsWith("/v1/media/")) return null
        val resolved = baseUrl.resolve(imageUrl) ?: return null
        if (!HttpClient.sameOrigin(resolved, baseUrl)) return null
        if (!resolved.encodedPath.startsWith("/v1/media/")) return null
        return resolved.toString()
    }

    // --- plumbing ---

    private data class RawResponse(
        val code: Int,
        val isSuccessful: Boolean,
        val retryAfter: String?,
        val body: String,
    )

    private suspend inline fun <reified T> getJson(path: String, params: List<Pair<String, String>> = emptyList()): ApiResult<T> {
        val url = url(path, params)
        return execute(Request.Builder().url(url).get().build())
    }

    private suspend inline fun <reified T> postJson(path: String, json: String): ApiResult<T> {
        val req = Request.Builder()
            .url(url(path))
            .post(json.toRequestBody(JsonMediaType))
            .build()
        return execute(req)
    }

    private suspend fun deleteRaw(path: String): ApiResult<Pair<Int, String>> {
        val req = Request.Builder().url(url(path)).delete().build()
        return when (val raw = executeRaw(req, MAX_HEALTH_RESPONSE_BYTES)) {
            is ApiResult.Ok -> ApiResult.Ok(raw.value.code to raw.value.body)
            is ApiResult.Http -> raw
            is ApiResult.Network -> raw
            is ApiResult.Malformed -> raw
        }
    }

    private suspend fun getRaw(path: String, maxBytes: Long = MAX_HEALTH_RESPONSE_BYTES): ApiResult<Pair<Int, String>> {
        val req = Request.Builder().url(url(path)).get().build()
        return when (val raw = executeRaw(req, maxBytes)) {
            is ApiResult.Ok -> ApiResult.Ok(raw.value.code to raw.value.body)
            is ApiResult.Http -> raw
            is ApiResult.Network -> raw
            is ApiResult.Malformed -> raw
        }
    }

    private suspend inline fun <reified T> execute(req: Request): ApiResult<T> {
        val raw = when (val res = executeRaw(req, MAX_JSON_RESPONSE_BYTES)) {
            is ApiResult.Ok -> res.value
            is ApiResult.Http -> return res
            is ApiResult.Network -> return res
            is ApiResult.Malformed -> return res
        }
        if (!raw.isSuccessful) {
            return errorResult(raw.code, raw.retryAfter, raw.body)
        }
        // SerializationException extends IllegalArgumentException: one catch covers both.
        return try {
            ApiResult.Ok(LumenJson.decodeFromString<T>(raw.body))
        } catch (e: IllegalArgumentException) {
            malformed(req, e)
        }
    }

    /** Logs the exception type only: decoder messages quote the body, which may hold a token. */
    private fun malformed(req: Request, e: Exception): ApiResult<Nothing> {
        Log.w("LumenApi", "Unreadable response from ${req.url.encodedPath}: ${e.javaClass.simpleName}")
        return ApiResult.Malformed
    }

    private suspend fun executeRaw(req: Request, maxBytes: Long): ApiResult<RawResponse> {
        return try {
            val raw = suspendCancellableCoroutine<RawResponse> { cont ->
                val call = client.newCall(req)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val result = response.use { resp ->
                                val body = resp.body.readBoundedUtf8(call, maxBytes)
                                RawResponse(
                                    code = resp.code,
                                    isSuccessful = resp.isSuccessful,
                                    retryAfter = resp.header("Retry-After"),
                                    body = body,
                                )
                            }
                            if (cont.isActive) cont.resume(result)
                        } catch (e: IOException) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }
                    }
                })
            }
            ApiResult.Ok(raw)
        } catch (e: IOException) {
            ApiResult.Network(e)
        }
    }

    private fun errorResult(status: Int, retryAfter: String?, body: String): ApiResult<Nothing> {
        val code = decodeOrNull<ApiErrorEnvelope>(body)?.let { ApiErrorCode.fromWire(it.error.code) }
            ?: if (status == 401) ApiErrorCode.Unauthorized else ApiErrorCode.Unknown("http_$status")
        val retrySecs = clampRetryAfterSecs(retryAfter?.trim()?.toLongOrNull())
        if (status == 401) return ApiResult.Http(ApiErrorCode.Unauthorized, status, retrySecs)
        return ApiResult.Http(code, status, retrySecs)
    }

    private fun url(path: String, params: List<Pair<String, String>> = emptyList()): HttpUrl {
        val b = baseUrl.resolve(path.trimStart('/'))!!.newBuilder()
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        return b.build()
    }

    private fun slideParams(position: Long?, size: SizeBucket, albumId: Long? = null): List<Pair<String, String>> {
        val params = mutableListOf("size" to size.wire)
        if (position != null) params += "position" to position.toString()
        if (albumId != null) params += "album_id" to albumId.toString()
        return params
    }

    companion object {
        /**
         * Normalize a user-entered server address to its origin, assuming `http://` when
         * no scheme is typed. Null when unusable; [serverAddressError] says why.
         */
        fun normalizeBaseUrl(raw: String): HttpUrl? =
            if (serverAddressError(raw) == null) parseAddress(raw)?.toOrigin() else null

        /** Why [raw] is not a usable server address, or null when it is one. */
        fun serverAddressError(raw: String): String? {
            val url = parseAddress(raw)
                ?: return "Enter a valid address, e.g. 192.168.1.50:8080 or https://lumen.local"
            return when {
                url.username.isNotEmpty() || url.password.isNotEmpty() ->
                    "Remove the username and password from the address"
                url.pathSegments.any { it.isNotEmpty() } ->
                    "Remove the path after the host and port: sub-paths are not supported"
                url.query != null || url.fragment != null ->
                    "Remove everything after ? or # from the address"
                else -> null
            }
        }

        /** [url] reduced to scheme, host and port; null when it is not an HTTP(S) URL. */
        fun originOf(url: String): HttpUrl? = url.toHttpUrlOrNull()?.toOrigin()

        /**
         * True when [raw] is contacted over cleartext HTTP: explicit `http://`,
         * or a bare address with no scheme (which [parseAddress] assumes is HTTP).
         * Blank is false (nothing to warn about yet).
         */
        fun isCleartextUrl(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return false
            return if ("://" in trimmed) {
                trimmed.startsWith("http://", ignoreCase = true)
            } else {
                true
            }
        }

        /** OkHttp only parses `http` and `https`, and never yields an empty host. */
        private fun parseAddress(raw: String): HttpUrl? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            return (if ("://" in trimmed) trimmed else "http://$trimmed").toHttpUrlOrNull()
        }

        private fun HttpUrl.toOrigin(): HttpUrl = newBuilder()
            .username("")
            .password("")
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()

        fun candidateUrl(host: String, port: Int): String {
            val unbracketed = host.trim().removePrefix("[").removeSuffix("]")
            val stripped = unbracketed.substringBefore('%')
            val formattedHost = if (':' in stripped) "[$stripped]" else stripped
            return "http://$formattedHost:$port"
        }

        /** True iff `GET /healthz` returned HTTP 200 with JSON `{"status":"ok"}`. */
        fun isHealthyResponse(code: Int, body: String): Boolean =
            code == 200 && decodeOrNull<HealthStatus>(body)?.status == "ok"

        /**
         * URLs to try, in order, for a discovered [url]: HTTPS first, then the
         * plaintext URL as discovered. An HTTPS URL is probed only as itself, so
         * a server already proven to speak TLS is never downgraded to HTTP.
         */
        fun probeUrls(url: String): List<String> =
            if (url.startsWith("http://", ignoreCase = true)) {
                listOf("https://" + url.substringAfter("://"), url)
            } else {
                listOf(url)
            }
    }
}

private fun ResponseBody.readBoundedUtf8(call: Call, maxBytes: Long): String {
    val contentLength = contentLength()
    if (contentLength > maxBytes) {
        call.cancel()
        throw ResponseTooLargeException(maxBytes)
    }
    val source = source()
    val buffer = Buffer()
    var total = 0L
    val limit = maxBytes + 1
    while (total < limit) {
        val read = source.read(buffer, limit - total)
        if (read == -1L) break
        total += read
    }
    if (total > maxBytes) {
        call.cancel()
        throw ResponseTooLargeException(maxBytes)
    }
    val charset = contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    return buffer.readString(charset)
}

/** Tolerant decode for callers that only need a fallback value on bad JSON. */
private inline fun <reified T> decodeOrNull(body: String): T? =
    try {
        LumenJson.decodeFromString<T>(body)
    } catch (_: Exception) {
        null
    }

private inline fun <R> ApiResult<Pair<Int, String>>.flatMap(
    f: (code: Int, body: String) -> ApiResult<R>,
): ApiResult<R> = when (this) {
    is ApiResult.Ok -> f(value.first, value.second)
    is ApiResult.Http -> this
    is ApiResult.Network -> this
    is ApiResult.Malformed -> this
}
