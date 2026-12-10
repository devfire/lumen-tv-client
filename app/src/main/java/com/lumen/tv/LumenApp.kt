package com.lumen.tv

import android.app.Application
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.lumen.tv.data.HttpClient
import com.lumen.tv.data.SessionStore

/** Application-wide singleton graph (no DI framework in this milestone). */
class LumenApp : Application(), SingletonImageLoader.Factory {

    /** One shared OkHttpClient: auth interceptor + Coil network fetches. */
    val sharedHttp: HttpClient by lazy {
        HttpClient(
            tokenSnapshot = { sessionStore.cachedToken },
            serverOriginSnapshot = { sessionStore.cachedServerOrigin },
        )
    }

    val sessionStore: SessionStore by lazy { SessionStore(this) }

    override fun newImageLoader(context: android.content.Context): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { sharedHttp.client }))
            }
            .build()
}
