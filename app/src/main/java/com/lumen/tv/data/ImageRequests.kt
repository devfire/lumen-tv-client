package com.lumen.tv.data

import android.content.Context
import coil3.request.ImageRequest
import coil3.size.Precision
/**
 * Single request builder shared by display and prefetch: identical data,
 * size, and cache keys, so a prefetched image is a memory/disk cache hit on
 * display. No manual bitmap allocation, downsampling, or `readBytes`.
 *
 * Coil/Android automatically downsamples via the bounded screen-size request
 * with [Precision.INEXACT] (any cached image ≥ target size is reused).
 */
object ImageRequests {
    /** One builder for display and prefetch: identical data, size, and cache keys. */
    fun request(
        context: Context,
        resolvedUrl: String,
        screenWidthPx: Int,
        screenHeightPx: Int,
    ): ImageRequest = ImageRequest.Builder(context)
        .data(resolvedUrl)
        .size(screenWidthPx, screenHeightPx)
        .precision(Precision.INEXACT)
        .memoryCacheKey(resolvedUrl)
        .diskCacheKey(resolvedUrl)
        .build()
}
