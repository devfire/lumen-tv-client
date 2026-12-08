package com.lumen.tv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.lumen.tv.LumenApp
import com.lumen.tv.data.LumenApi

object Routes {
    const val SERVER = "server"
    const val PAIRING = "pairing"
    const val SLIDESHOW = "slideshow"
    const val SETTINGS = "settings"
}

/** Entry routing: no server URL or no token → setup/pairing, never TV API. */
@Composable
fun NavGraph(app: LumenApp) {
    val nav = rememberNavController()
    val session by app.sessionStore.session.collectAsState(initial = null)
    // NavHost freezes startDestination at first composition; creating it
    // before the persisted session loads would strand paired users on the
    // setup screen. Render nothing until the first emission arrives.
    val loaded = session ?: return
    val start = when {
        loaded.serverUrl.isEmpty() -> Routes.SERVER
        loaded.deviceToken == null -> Routes.PAIRING
        else -> Routes.SLIDESHOW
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
                        nav.navigate(Routes.SLIDESHOW) {
                            popUpTo(Routes.PAIRING) { inclusive = true }
                        }
                    },
                )
                PairingScreen(vm = vm)
            }
        }
        composable(Routes.SLIDESHOW) {
            val sessionNow = session
            val api = remember(sessionNow?.serverUrl) {
                sessionNow?.serverUrl?.let { LumenApi.normalizeBaseUrl(it) }
                    ?.let { LumenApi(it, app.sharedHttp.client) }
            }
            if (api != null && sessionNow?.deviceToken != null) {
                SlideshowScreen(
                    api = api,
                    store = app.sessionStore,
                    onUnauthorized = {
                        nav.navigate(Routes.PAIRING) {
                            popUpTo(Routes.SLIDESHOW) { inclusive = true }
                        }
                    },
                    onOpenSettings = { nav.navigate(Routes.SETTINGS) },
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
