package com.lumen.tv.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest

/**
 * Fullscreen photo. A new [retryNonce] loads the same [request] again:
 * [AsyncImage] treats an equal request as unchanged and never restarts a failed
 * one, so only replacing the node under a new [key] retries it.
 */
@Composable
internal fun PhotoSlide(
    request: ImageRequest,
    retryNonce: Int,
    imageLoader: ImageLoader,
    onSuccess: (AsyncImagePainter.State.Success) -> Unit,
    onError: (AsyncImagePainter.State.Error) -> Unit,
    contentDescription: String = "Slideshow photo",
) {
    key(retryNonce) {
        AsyncImage(
            model = request,
            contentDescription = contentDescription,
            modifier = Modifier.fillMaxSize(),
            imageLoader = imageLoader,
            contentScale = ContentScale.Fit,
            onSuccess = onSuccess,
            onError = onError,
        )
    }
}
