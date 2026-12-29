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
import androidx.navigation.compose.currentBackStackEntryAsState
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

    /** Null [albumId] = whole library: the argument is omitted entirely. */
    fun photoGrid(albumId: Long?, title: String): String =
        "$PHOTOS?title=${Uri.encode(title)}" + (albumId?.let { "&albumId=$it" } ?: "")

    /** [start] is the picked photo's slideshow position (0-based). */
    fun slideshow(albumId: Long?, start: Long): String =
        "$SLIDESHOW?start=$start" + (albumId?.let { "&albumId=$it" } ?: "")
}

/** API client for the current session's server URL, rebuilt only when it changes. */
@Composable
private fun rememberLumenApi(app: LumenApp, session: Session?): LumenApi? =
    remember(session?.serverUrl) { app.apiFor(session?.serverUrl) }

/** Parse the optional `albumId` argument; absent = whole library. */
private fun albumIdArg(backStack: androidx.navigation.NavBackStackEntry): Long? =
    backStack.arguments?.getString("albumId")?.toLongOrNull()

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

/** Navigate to a route, refusing to stack a second copy of the destination on top. */
internal fun NavController.navigateSingleTop(route: String) {
    navigate(route) { launchSingleTop = true }
}

/**
 * True when [route] is an authenticated destination that cannot render without
 * a token: losing the token there must route to pairing instead of leaving a
 * blank screen. Setup/pairing routes render without a token, so they stay.
 */
internal fun shouldRouteToPairingOnTokenLoss(route: String?): Boolean =
    route != null && (
        route == Routes.ALBUMS ||
            route == Routes.SETTINGS ||
            route.startsWith(Routes.PHOTOS) ||
            route.startsWith(Routes.SLIDESHOW)
        )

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
    // One auth-boundary route for every screen: any ViewModel that clears the
    // token (401, sign-out, migration) lands here, with the current
    // NavController — never a callback captured by a ViewModel that outlives
    // an activity recreation.
    val currentEntry by nav.currentBackStackEntryAsState()
    var hadToken by remember { mutableStateOf(loaded.deviceToken != null) }
    LaunchedEffect(loaded.deviceToken) {
        val tokenNow = loaded.deviceToken
        if (tokenNow == null && hadToken) {
            hadToken = false
            if (shouldRouteToPairingOnTokenLoss(currentEntry?.destination?.route)) {
                nav.navigateClearingBackStack(Routes.PAIRING)
            }
        } else {
            hadToken = tokenNow != null
        }
    }
    NavHost(navController = nav, startDestination = start) {
        composable(Routes.SERVER) {
            val vm: ServerUrlViewModel = viewModel(
                factory = ServerUrlViewModel.factory(app),
            )
            LaunchedEffect(vm) {
                vm.events.collect {
                    nav.navigate(Routes.PAIRING) {
                        popUpTo(Routes.PAIRING) { inclusive = true }
                        launchSingleTop = true
                    }
                }
            }
            ServerUrlScreen(vm = vm)
        }
        composable(Routes.PAIRING) {
            val sessionNow = session
            val api = rememberLumenApi(app, sessionNow)
            if (api != null) {
                val vm: PairingViewModel = viewModel(
                    key = sessionNow?.serverUrl,
                    factory = PairingViewModel.factory(api, app.sessionStore, sessionNow?.serverUrl ?: ""),
                )
                LaunchedEffect(vm) {
                    vm.events.collect { nav.navigateClearingBackStack(Routes.ALBUMS) }
                }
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
            val api = rememberLumenApi(app, sessionNow)
            if (api != null && sessionNow?.deviceToken != null) {
                val vm: AlbumPickerViewModel = viewModel(
                    key = "albums:" + (sessionNow?.serverUrl ?: ""),
                    factory = AlbumPickerViewModel.factory(
                        api = api,
                        store = app.sessionStore,
                    ),
                )
                LaunchedEffect(vm) {
                    vm.events.collect { pick ->
                        nav.navigateSingleTop(Routes.photoGrid(pick.albumId, pick.title))
                    }
                }
                AlbumPickerScreen(
                    vm = vm,
                    api = api,
                    lastAlbumId = sessionNow?.albumId,
                    onOpenSettings = { nav.navigateSingleTop(Routes.SETTINGS) },
                )
            }
        }
        composable(
            route = "${Routes.PHOTOS}?title={title}&albumId={albumId}",
            arguments = listOf(
                navArgument("title") { type = NavType.StringType; defaultValue = "" },
                navArgument("albumId") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) { backStack ->
            val albumId = albumIdArg(backStack)
            val title = backStack.arguments?.getString("title")?.takeIf { it.isNotBlank() } ?: "All photos"
            val sessionNow = session
            val api = rememberLumenApi(app, sessionNow)
            if (api != null && sessionNow?.deviceToken != null) {
                val vm: PhotoGridViewModel = viewModel(
                    key = "photos:" + (sessionNow?.serverUrl ?: "") + "#" + (albumId?.toString() ?: "all"),
                    factory = PhotoGridViewModel.factory(
                        api = api,
                        store = app.sessionStore,
                        albumId = albumId,
                    ),
                )
                PhotoGridScreen(
                    vm = vm,
                    api = api,
                    title = title,
                    onBack = { nav.popBackStack() },
                    onPick = { position -> nav.navigateSingleTop(Routes.slideshow(albumId, position)) },
                    onOpenSettings = { nav.navigateSingleTop(Routes.SETTINGS) },
                )
            }
        }
        composable(
            route = "${Routes.SLIDESHOW}?start={start}&albumId={albumId}",
            arguments = listOf(
                navArgument("start") { type = NavType.LongType; defaultValue = 0L },
                navArgument("albumId") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) { backStack ->
            val albumId = albumIdArg(backStack)
            val start = backStack.arguments?.getLong("start") ?: 0L
            val sessionNow = session
            val api = rememberLumenApi(app, sessionNow)
            if (api != null && sessionNow?.deviceToken != null) {
                SlideshowScreen(
                    api = api,
                    store = app.sessionStore,
                    albumId = albumId,
                    startPosition = start,
                    onOpenSettings = { nav.navigateSingleTop(Routes.SETTINGS) },
                    // Back returns to the grid the photo was picked from.
                    onBack = { nav.popBackStack() },
                )
            }
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                app = app,
                onBack = { nav.popBackStack() },
            )
        }
    }
}
