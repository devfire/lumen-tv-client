package com.lumen.tv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.lumen.tv.LumenApp
import com.lumen.tv.data.LumenApi

object Routes {
    const val SERVER = "server"
    const val PAIRING = "pairing"
    const val ALBUMS = "albums"
    const val SLIDESHOW = "slideshow"
    const val SETTINGS = "settings"

    /** -1 sentinel = whole library (no `album_id` sent). */
    fun slideshow(albumId: Long?): String = "$SLIDESHOW?albumId=${albumId ?: -1L}"
}

/** Entry routing: no server URL or no token → setup/pairing, else the album picker. */
@Composable
fun NavGraph(app: LumenApp) {
    val nav = rememberNavController()
    val session by app.sessionStore.session.collectAsState(initial = null)
    // NavHost freezes startDestination at first composition; creating it
    // before the persisted session loads would strand paired users on the
    // setup screen. Render nothing until the first emission arrives.
    val loaded = session ?: return
    // The auth interceptor reads a synchronous in-memory token snapshot;
    // on a cold start it is empty until refreshed from DataStore. An API
    // call made before that would 401 and clear the persisted token, so
    // no screen (and no API call) may compose until the refresh lands.
    var tokenReady by remember { mutableStateOf(false) }
    LaunchedEffect(loaded.deviceToken) {
        tokenReady = false
        app.sessionStore.refreshCache()
        tokenReady = true
    }
    if (!tokenReady) return
    val start = when {
        loaded.serverUrl.isEmpty() -> Routes.SERVER
        loaded.deviceToken == null -> Routes.PAIRING
        else -> Routes.ALBUMS
    }
    NavHost(navController = nav, startDestination = start) {
        composable(Routes.SERVER) {
            val vm: ServerUrlViewModel = viewModel(
                factory = ServerUrlViewModel.factory(app) { nav.navigate(Routes.PAIRING) },
            )
            ServerUrlScreen(vm = vm)
        }
        composable(Routes.PAIRING) {
            val sessionNow = session
            val api = remember(sessionNow?.serverUrl) {
                sessionNow?.serverUrl?.let { LumenApi.normalizeBaseUrl(it) }
                    ?.let { LumenApi(it, app.sharedHttp.client) }
            }
            if (api != null) {
                val vm: PairingViewModel = viewModel(
                    key = sessionNow?.serverUrl,
                    factory = PairingViewModel.factory(api, app.sessionStore, sessionNow?.serverUrl ?: "") {
                        nav.navigate(Routes.ALBUMS) {
                            popUpTo(Routes.PAIRING) { inclusive = true }
                        }
                    },
                )
                PairingScreen(vm = vm)
            }
        }
        composable(Routes.ALBUMS) {
            val sessionNow = session
            val api = remember(sessionNow?.serverUrl) {
                sessionNow?.serverUrl?.let { LumenApi.normalizeBaseUrl(it) }
                    ?.let { LumenApi(it, app.sharedHttp.client) }
            }
            if (api != null && sessionNow?.deviceToken != null) {
                val vm: AlbumPickerViewModel = viewModel(
                    key = "albums:" + (sessionNow?.serverUrl ?: ""),
                    factory = AlbumPickerViewModel.factory(
                        api = api,
                        store = app.sessionStore,
                        onUnauthorized = {
                            nav.navigate(Routes.PAIRING) {
                                popUpTo(Routes.ALBUMS) { inclusive = true }
                            }
                        },
                        onPicked = { albumId -> nav.navigate(Routes.slideshow(albumId)) },
                    ),
                )
                AlbumPickerScreen(
                    vm = vm,
                    api = api,
                    lastAlbumId = sessionNow?.albumId,
                    onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                )
            }
        }
        composable(
            route = "${Routes.SLIDESHOW}?albumId={albumId}",
            arguments = listOf(navArgument("albumId") { type = NavType.LongType; defaultValue = -1L }),
        ) { backStack ->
            val rawAlbum = backStack.arguments?.getLong("albumId") ?: -1L
            val albumId = rawAlbum.takeIf { it >= 0 }
            val sessionNow = session
            val api = remember(sessionNow?.serverUrl) {
                sessionNow?.serverUrl?.let { LumenApi.normalizeBaseUrl(it) }
                    ?.let { LumenApi(it, app.sharedHttp.client) }
            }
            if (api != null && sessionNow?.deviceToken != null) {
                SlideshowScreen(
                    api = api,
                    store = app.sessionStore,
                    albumId = albumId,
                    onUnauthorized = {
                        nav.navigate(Routes.PAIRING) {
                            popUpTo(Routes.ALBUMS) { inclusive = true }
                        }
                    },
                    onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                    onBackToAlbums = { nav.popBackStack(Routes.ALBUMS, inclusive = false) },
                )
            }
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                app = app,
                onSignedOut = {
                    nav.navigate(Routes.PAIRING) {
                        popUpTo(Routes.SETTINGS) { inclusive = true }
                    }
                },
                onBack = { nav.popBackStack() },
            )
        }
    }
}
