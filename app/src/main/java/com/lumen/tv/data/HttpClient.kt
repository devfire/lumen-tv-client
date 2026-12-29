package com.lumen.tv.data

import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/**
 * One shared [OkHttpClient] for API calls and Coil image fetches (the same
 * instance is handed to Coil's `OkHttpNetworkFetcherFactory`, otherwise every
 * image request is unauthenticated and returns 401).
 *
 * Adds `Authorization: Bearer` to `/v1/` paths except the unauthenticated pairing
 * endpoints, **only** when the request targets the exact paired server origin
 * (`scheme`, `host`, `port`). Both snapshots are read from in-memory values
 * maintained by [SessionStore] because interceptors are synchronous.
 */
class HttpClient(
    private val tokenSnapshot: () -> String? = { null },
    private val serverOriginSnapshot: () -> HttpUrl? = { null },
) {
    private fun authInterceptor(originProvider: () -> HttpUrl?): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val token = tokenSnapshot()
        val allowedOrigin = originProvider()
        val authed = if (
            token != null &&
            allowedOrigin != null &&
            shouldAttachAuth(request.url, allowedOrigin)
        ) {
            request.newBuilder()
                .header("Authorization", "Bearer $token")
                .build()
        } else {
            request
        }
        chain.proceed(authed)
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(authInterceptor(serverOriginSnapshot))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Derived [OkHttpClient] (sharing connection pool, dispatcher, and the
     * same-origin auth interceptor) with a longer read timeout for slow video
     * starts and seeks. It applies per read, so it does not limit stream length,
     * but a connection that goes silent still fails and gets retried.
     */
    val videoClient: OkHttpClient = client.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * Derived [OkHttpClient] (sharing connection pool and dispatcher) whose auth
     * interceptor is scoped strictly to [origin]. Used only after explicit user
     * confirmation when migrating an existing token to a new server IP.
     */
    fun clientForOrigin(origin: HttpUrl): OkHttpClient =
        client.newBuilder()
            .apply { interceptors().clear() }
            .addInterceptor(authInterceptor { origin })
            .build()

    /**
     * Raw response plumbing for tests and Coil; prefer [LumenApi] for parsing.
     */
    internal fun raw(): OkHttpClient = client

    companion object {
        /** Paths that carry `Authorization: Bearer`. */
        fun needsAuth(path: String): Boolean =
            path.startsWith("/v1/") && !path.startsWith("/v1/pair")

        /** True iff [url] has the exact same `scheme`, `host`, and `port` as [origin]. */
        fun sameOrigin(url: HttpUrl, origin: HttpUrl): Boolean =
            url.scheme == origin.scheme &&
                url.host.equals(origin.host, ignoreCase = true) &&
                url.port == origin.port

        /** True iff `Authorization: Bearer` may be attached to [url] for [allowedOrigin]. */
        fun shouldAttachAuth(url: HttpUrl, allowedOrigin: HttpUrl): Boolean =
            sameOrigin(url, allowedOrigin) && needsAuth(url.encodedPath)
    }
}
