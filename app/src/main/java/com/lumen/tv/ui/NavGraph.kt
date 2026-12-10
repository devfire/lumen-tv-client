package com.lumen.tv.ui

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.lumen.tv.LumenApp
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.Session

object Routes {
    const val SERVER = "server"
    const val PAIRING = "pairing"
    const val ALBUMS = "albums"
    const val PHOTOS = "photos"
    const val SLIDESHOW = "slideshow"
    const val SETTINGS = "settings"

    /** -1 sentinel = whole library (no `album_id` sent). */
    fun photoGrid(albumId: Long?, title: String): String =
        "$PHOTOS?albumId=${albumId ?: -1L}&title=${Uri.encode(title)}"

    /** [start] is the picked photo's slideshow position (0-based). */
    fun slideshow(albumId: Long?, start: Long): String =
        "$SLIDESHOW?albumId=${albumId ?: -1L}&start=$start"
}

internal fun initialRouteFor(session: Session): String = when {
    session.serverUrl.isEmpty() -> Routes.SERVER
    session.deviceToken == null -> Routes.PAIRING
    else -> Routes.ALBUMS
}

/** Navigate across an auth boundary, wiping every prior screen from the back stack. */
internal fun NavController.navigateClearingBackStack(route: String) {
    navigate(route) {
        popUpTo(graph.id) { inclusive = true }
        launchSingleTop = true
    }
}

/** Navigate from pairing to server setup without duplicating [Routes.SERVER] on the stack. */
internal fun NavController.navigateToChangeServer() {
    if (!popBackStack(Routes.SERVER, inclusive = false)) {
        navigate(Routes.SERVER) {
            launchSingleTop = true
        }
    }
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
    // no screen (and no API call) may compose until the initial refresh lands.
    // Subsequent writes (setPairing, clearToken, setServerUrl) update the
    // in-memory cache synchronously in SessionStore, so we only gate cold start.
    var tokenReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        app.sessionStore.refreshCache()
        tokenReady = true
    }
    if (!tokenReady) return
    val start = remember { initialRouteFor(loaded) }
    NavHost(navController = nav, startDestination = start) {
        composable(Routes.SERVER) {
            val vm: ServerUrlViewModel = viewModel(
                factory = ServerUrlViewModel.factory(app) {
                    nav.navigate(Routes.PAIRING) {
                        popUpTo(Routes.PAIRING) { inclusive = true }
                        launchSingleTop = true
                    }
                },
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
                        nav.navigateClearingBackStack(Routes.ALBUMS)
                    },
                )
                PairingScreen(
                    vm = vm,
                    onChangeServer = { nav.navigateToChangeServer() },
                )
            } else {
                LaunchedEffect(Unit) {
                    nav.navigateClearingBackStack(Routes.SERVER)
                }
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
                            nav.navigateClearingBackStack(Routes.PAIRING)
                        },
                        onPicked = { albumId, title -> nav.navigate(Routes.photoGrid(albumId, title)) },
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
            route = "${Routes.PHOTOS}?albumId={albumId}&title={title}",
            arguments = listOf(
                navArgument("albumId") { type = NavType.LongType; defaultValue = -1L },
                navArgument("title") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { backStack ->
            val albumId = (backStack.arguments?.getLong("albumId") ?: -1L).takeIf { it >= 0 }
            val title = backStack.arguments?.getString("title")?.takeIf { it.isNotBlank() } ?: "All photos"
            val sessionNow = session
            val api = remember(sessionNow?.serverUrl) {
                sessionNow?.serverUrl?.let { LumenApi.normalizeBaseUrl(it) }
                    ?.let { LumenApi(it, app.sharedHttp.client) }
            }
            if (api != null && sessionNow?.deviceToken != null) {
                val vm: PhotoGridViewModel = viewModel(
                    key = "photos:" + (sessionNow?.serverUrl ?: "") + "#" + (albumId?.toString() ?: "all"),
                    factory = PhotoGridViewModel.factory(
                        api = api,
                        store = app.sessionStore,
                        albumId = albumId,
                        onUnauthorized = {
                            nav.navigateClearingBackStack(Routes.PAIRING)
                        },
                    ),
                )
                PhotoGridScreen(
                    vm = vm,
                    api = api,
                    title = title,
                    onBack = { nav.popBackStack() },
                    onPick = { position -> nav.navigate(Routes.slideshow(albumId, position)) },
                    onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                )
            }
        }
        composable(
            route = "${Routes.SLIDESHOW}?albumId={albumId}&start={start}",
            arguments = listOf(
                navArgument("albumId") { type = NavType.LongType; defaultValue = -1L },
                navArgument("start") { type = NavType.LongType },
            ),
        ) { backStack ->
            val args = backStack.arguments
            val albumId = (args?.getLong("albumId") ?: -1L).takeIf { it >= 0 }
            val start = args?.getLong("start") ?: 0L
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
                    startPosition = start,
                    onUnauthorized = {
                        nav.navigateClearingBackStack(Routes.PAIRING)
                    },
                    onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                    // Back returns to the grid the photo was picked from.
                    onBack = { nav.popBackStack() },
                )
            }
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                app = app,
                onSignedOut = {
                    nav.navigateClearingBackStack(Routes.PAIRING)
                },
                onBack = { nav.popBackStack() },
            )
        }
    }
}
