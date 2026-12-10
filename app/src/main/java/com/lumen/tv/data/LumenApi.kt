package com.lumen.tv.data

import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private val JsonMediaType = "application/json".toMediaType()

/** Tolerant wire decoding: additive server fields never break the client. */
val LumenJson = Json {
    ignoreUnknownKeys = true
    classDiscriminator = "status"
    explicitNulls = false
}

val SizeBuckets = setOf("720p", "1080p", "4k")

const val DEFAULT_SIZE = "1080p"
const val DEFAULT_PEEK_N = 3
const val MAX_PEEK_N = 8

/**
 * Thin OkHttp wrapper over the TV API. Slideshow calls send `album_id`
 * only when an album is picked; omitted, the server defaults to the
 * whole library.
 *
 * Query discipline: only send `position`/`album_id` when non-null, `size` from
 * [SizeBuckets], `n` clamped to [MAX_PEEK_N]. Never send unknown keys
 * (`deny_unknown_fields` → 400).
 */
class LumenApi(
    baseUrl: HttpUrl,
    private val client: OkHttpClient,
) {
    val baseUrl: HttpUrl = baseUrl.normalizeBase()

    // --- pairing (unauthenticated) ---

    fun startPair(): ApiResult<PairStart> =
        postJson("/v1/pair", "{}")

    fun pollPair(deviceCode: String): ApiResult<PairPoll> {
        if (deviceCode.isEmpty()) {
            return ApiResult.Http(ApiErrorCode.BadRequest, status = 400)
        }
        return postJson("/v1/pair/poll", """{"device_code":"${deviceCode.jsonEscape()}"}""")
    }

    // --- TV API (authenticated via shared-client interceptor) ---

    fun me(): ApiResult<Me> = getJson("/v1/me")

    fun albums(): ApiResult<Albums> = getJson("/v1/albums")

    fun slideNext(position: Long?, size: String = DEFAULT_SIZE, albumId: Long? = null): ApiResult<Slide> =
        getJson("/v1/slideshow/next", slideParams(position, size, albumId))

    fun slidePrev(position: Long?, size: String = DEFAULT_SIZE, albumId: Long? = null): ApiResult<Slide> =
        getJson("/v1/slideshow/prev", slideParams(position, size, albumId))

    fun peek(position: Long?, n: Int = DEFAULT_PEEK_N, size: String = DEFAULT_SIZE, albumId: Long? = null): ApiResult<Peek> {
        val params = slideParams(position, size, albumId).toMutableList()
        params += "n" to n.coerceIn(1, MAX_PEEK_N).toString()
        return getJson("/v1/slideshow/peek", params)
    }

    // --- setup validation (unauthenticated) ---

    /** `GET /healthz` must be 200 `{"status":"ok"}`. */
    fun health(): ApiResult<Unit> = getRaw("/healthz").flatMap { code, body ->
        if (code == 200 && body.contains("\"ok\"")) ApiResult.Ok(Unit)
        else ApiResult.Http(ApiErrorCode.Unknown("unhealthy"), code)
    }

    /** `GET /readyz`: 200 ready; 503 listed-but-greyed; anything else unusable. */
    fun ready(): ApiResult<Boolean> = getRaw("/readyz").flatMap { code, _ ->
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

    private inline fun <reified T> getJson(path: String, params: List<Pair<String, String>> = emptyList()): ApiResult<T> {
        val url = url(path, params)
        return execute(Request.Builder().url(url).get().build())
    }

    private inline fun <reified T> postJson(path: String, json: String): ApiResult<T> {
        val req = Request.Builder()
            .url(url(path))
            .post(json.toRequestBody(JsonMediaType))
            .build()
        return execute(req)
    }

    private fun getRaw(path: String): ApiResult<Pair<Int, String>> {
        val req = Request.Builder().url(url(path)).get().build()
        return try {
            client.newCall(req).execute().use { resp ->
                ApiResult.Ok(resp.code to (resp.body?.string() ?: ""))
            }
        } catch (e: IOException) {
            ApiResult.Network(e)
        }
    }

    private inline fun <reified T> execute(req: Request): ApiResult<T> {
        val resp = try {
            client.newCall(req).execute()
        } catch (e: IOException) {
            return ApiResult.Network(e)
        }
        return resp.use {
            val body = it.body?.string() ?: ""
            if (!it.isSuccessful) {
                return errorResult(it.code, it.header("Retry-After"), body)
            }
            try {
                ApiResult.Ok(LumenJson.decodeFromString<T>(body))
            } catch (e: SerializationException) {
                ApiResult.Http(ApiErrorCode.Unknown("decode_error"), it.code)
            } catch (e: IllegalArgumentException) {
                ApiResult.Http(ApiErrorCode.Unknown("decode_error"), it.code)
            }
        }
    }

    private fun errorResult(status: Int, retryAfter: String?, body: String): ApiResult<Nothing> {
        val code = try {
            ApiErrorCode.fromWire(LumenJson.decodeFromString<ApiErrorEnvelope>(body).error.code)
        } catch (_: Exception) {
            if (status == 401) ApiErrorCode.Unauthorized else ApiErrorCode.Unknown("http_$status")
        }
        val retrySecs = retryAfter?.trim()?.toLongOrNull()?.coerceAtLeast(0)
        if (status == 401) return ApiResult.Http(ApiErrorCode.Unauthorized, status, retrySecs)
        return ApiResult.Http(code, status, retrySecs)
    }

    private fun url(path: String, params: List<Pair<String, String>> = emptyList()): HttpUrl {
        val b = baseUrl.resolve(path.trimStart('/'))!!.newBuilder()
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        return b.build()
    }

    private fun slideParams(position: Long?, size: String, albumId: Long? = null): List<Pair<String, String>> {
        val params = mutableListOf("size" to (size.takeIf { it in SizeBuckets } ?: DEFAULT_SIZE))
        if (position != null) params += "position" to position.toString()
        if (albumId != null) params += "album_id" to albumId.toString()
        return params
    }

    companion object {
        /**
         * Normalize user-entered server URL: strip trailing `/`, require
         * `http` or `https` scheme, reject empty host. Null when unusable.
         */
        fun normalizeBaseUrl(raw: String): HttpUrl? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val url = trimmed.toHttpUrlOrNull() ?: return null
            if (url.scheme != "http" && url.scheme != "https") return null
            if (url.host.isEmpty()) return null
            return url
        }

        fun candidateUrl(host: String, port: Int): String {
            val unbracketed = host.trim().removePrefix("[").removeSuffix("]")
            val stripped = unbracketed.substringBefore('%')
            val formattedHost = if (':' in stripped) "[$stripped]" else stripped
            return "http://$formattedHost:$port"
        }
    }
}

private fun HttpUrl.normalizeBase(): HttpUrl {
    val s = toString().trimEnd('/')
    return s.toHttpUrlOrNull() ?: this
}

private inline fun <R> ApiResult<Pair<Int, String>>.flatMap(
    f: (code: Int, body: String) -> ApiResult<R>,
): ApiResult<R> = when (this) {
    is ApiResult.Ok -> f(value.first, value.second)
    is ApiResult.Http -> this
    is ApiResult.Network -> this
}

private fun String.jsonEscape(): String = replace("\\", "\\\\").replace("\"", "\\\"")
