package com.lumen.tv

import android.app.Application
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.lumen.tv.data.HttpClient
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore

internal const val IMAGE_MEMORY_CACHE_PERCENT = 0.25
/** Deep enough to hold many 17-slide windows of bucket-sized images for FF/RW scrubbing. */
internal const val IMAGE_DISK_CACHE_MAX_BYTES = 512L * 1024 * 1024

/** Application-wide singleton graph (no DI framework in this milestone). */
class LumenApp : Application(), SingletonImageLoader.Factory {

    /** One shared OkHttpClient: auth interceptor + Coil network fetches. */
    val sharedHttp: HttpClient by lazy {
        HttpClient(
            tokenSnapshot = { sessionStore.cachedToken },
            serverOriginSnapshot = { sessionStore.cachedServerOrigin },
        )
    }

    /** Authenticated streaming data source for ExoPlayer video playback. */
    @get:androidx.annotation.OptIn(UnstableApi::class)
    val videoDataSourceFactory: OkHttpDataSource.Factory by lazy {
        OkHttpDataSource.Factory(sharedHttp.videoClient)
    }

    val sessionStore: SessionStore by lazy { SessionStore(this) }

    /** API client for a persisted/generated server URL; null when the URL is unusable. */
    fun apiFor(rawUrl: String?): LumenApi? =
        rawUrl?.let { LumenApi.normalizeBaseUrl(it) }?.let { LumenApi(it, sharedHttp.client) }

    /** Like [apiFor], but with a client that sends the bearer token to a new origin (migration only). */
    fun apiForOrigin(rawUrl: String): LumenApi? =
        LumenApi.normalizeBaseUrl(rawUrl)?.let { LumenApi(it, sharedHttp.clientForOrigin(it)) }

    @OptIn(ExperimentalCoilApi::class)
    override fun newImageLoader(context: android.content.Context): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { sharedHttp.client },
                        cacheStrategy = { CacheControlCacheStrategy() },
                    ),
                )
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, IMAGE_MEMORY_CACHE_PERCENT)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache"))
                    .maxSizeBytes(IMAGE_DISK_CACHE_MAX_BYTES)
                    .build()
            }
            .build()
}
