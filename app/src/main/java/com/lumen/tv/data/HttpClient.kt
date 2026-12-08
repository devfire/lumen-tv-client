package com.lumen.tv.data

import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/**
 * One shared [OkHttpClient] for API calls and Coil image fetches (the same
 * instance is handed to Coil's `OkHttpNetworkFetcherFactory`, otherwise every
 * image request is unauthenticated and returns 401).
 *
 * Adds `Authorization: Bearer` to `/v1/` paths except the unauthenticated pairing
 * endpoints. The token is read from an in-memory snapshot (maintained by
 * [SessionStore]) because interceptors are synchronous.
 */
class HttpClient(tokenSnapshot: () -> String? = { null }) {
    private val authInterceptor = Interceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val needsAuth = path.startsWith("/v1/") && !path.startsWith("/v1/pair")
        val token = tokenSnapshot()
        val authed = if (needsAuth && token != null) {
            request.newBuilder()
                .header("Authorization", "Bearer $token")
                .build()
        } else {
            request
        }
        chain.proceed(authed)
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(authInterceptor)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Raw response plumbing for tests and Coil; prefer [LumenApi] for parsing.
     */
    internal fun raw(): OkHttpClient = client

    companion object {
        /** Paths that carry `Authorization: Bearer`. */
        fun needsAuth(path: String): Boolean =
            path.startsWith("/v1/") && !path.startsWith("/v1/pair")
    }
}
