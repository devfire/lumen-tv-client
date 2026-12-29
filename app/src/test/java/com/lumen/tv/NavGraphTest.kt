package com.lumen.tv

import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.navigation.navArgument
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.Session
import com.lumen.tv.ui.Routes
import com.lumen.tv.ui.initialRouteFor
import com.lumen.tv.ui.navigateClearingBackStack
import com.lumen.tv.ui.navigateToChangeServer
import com.lumen.tv.ui.shouldRouteToPairingOnTokenLoss
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Navigation back-stack clearing across auth boundaries and initial-route selection. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NavGraphTest {

    private fun navController(startDestination: String): NavHostController {
        val nav = NavHostController(ApplicationProvider.getApplicationContext())
        nav.navigatorProvider.addNavigator(ComposeNavigator())
        nav.graph = nav.createGraph(startDestination = startDestination) {
            composable(Routes.SERVER) {}
            composable(Routes.PAIRING) {}
            composable(Routes.ALBUMS) {}
            composable(
                route = "${Routes.PHOTOS}?title={title}&albumId={albumId}",
                arguments = listOf(
                    navArgument("title") { type = NavType.StringType; defaultValue = "" },
                    navArgument("albumId") { type = NavType.StringType; nullable = true; defaultValue = null },
                ),
            ) {}
            composable(
                route = "${Routes.SLIDESHOW}?start={start}&albumId={albumId}",
                arguments = listOf(
                    navArgument("start") { type = NavType.LongType; defaultValue = 0L },
                    navArgument("albumId") { type = NavType.StringType; nullable = true; defaultValue = null },
                ),
            ) {}
            composable(Routes.SETTINGS) {}
        }
        return nav
    }

    @Test
    fun pairingApprovalClearsServerAndPairingFromBackStack() {
        val nav = navController(startDestination = Routes.SERVER)
        nav.navigate(Routes.PAIRING)
        assertEquals(Routes.PAIRING, nav.currentDestination?.route)

        nav.navigateClearingBackStack(Routes.ALBUMS)

        assertEquals(Routes.ALBUMS, nav.currentDestination?.route)
        assertFalse("Back from ALBUMS should not return to SERVER or PAIRING", nav.popBackStack())
    }

    @Test
    fun signOutFromSettingsClearsAllAuthenticatedScreens() {
        val nav = navController(startDestination = Routes.ALBUMS)
        nav.navigate(Routes.photoGrid(albumId = 42L, title = "Trip"))
        nav.navigate(Routes.slideshow(albumId = 42L, start = 3L))
        nav.navigate(Routes.SETTINGS)
        assertEquals(Routes.SETTINGS, nav.currentDestination?.route)

        nav.navigateClearingBackStack(Routes.PAIRING)

        assertEquals(Routes.PAIRING, nav.currentDestination?.route)
        assertFalse("Back from PAIRING should not return to SETTINGS/SLIDESHOW/PHOTOS/ALBUMS", nav.popBackStack())
    }

    @Test
    fun unauthorizedFromSlideshowClearsEntireBackStack() {
        val nav = navController(startDestination = Routes.ALBUMS)
        nav.navigate(Routes.photoGrid(albumId = null, title = "All photos"))
        nav.navigate(Routes.slideshow(albumId = null, start = 0L))

        nav.navigateClearingBackStack(Routes.PAIRING)

        assertEquals(Routes.PAIRING, nav.currentDestination?.route)
        assertFalse("Back from PAIRING should not return to stale authenticated routes", nav.popBackStack())
    }

    @Test
    fun initialRouteMatchesSessionState() {
        assertEquals(Routes.SERVER, initialRouteFor(Session()))
        assertEquals(
            Routes.PAIRING,
            initialRouteFor(Session(serverUrl = "http://192.168.1.50:8080/", deviceToken = null)),
        )
        assertEquals(
            Routes.ALBUMS,
            initialRouteFor(Session(serverUrl = "http://192.168.1.50:8080/", deviceToken = "tok-1")),
        )
    }

    @Test
    fun changeServerFromPairingRootNavigatesToServer() {
        val nav = navController(startDestination = Routes.PAIRING)
        assertEquals(Routes.PAIRING, nav.currentDestination?.route)

        nav.navigateToChangeServer()

        assertEquals(Routes.SERVER, nav.currentDestination?.route)
        // Pressing Back from SERVER returns to PAIRING if the user cancels.
        assertEquals(true, nav.popBackStack())
        assertEquals(Routes.PAIRING, nav.currentDestination?.route)
    }

    @Test
    fun changeServerFromPairingPopsToExistingServer() {
        val nav = navController(startDestination = Routes.SERVER)
        nav.navigate(Routes.PAIRING)
        assertEquals(Routes.PAIRING, nav.currentDestination?.route)

        nav.navigateToChangeServer()

        assertEquals(Routes.SERVER, nav.currentDestination?.route)
        assertFalse("SERVER should not be duplicated on the back stack", nav.popBackStack())
    }

    @Test
    fun tokenLossRoutesToPairingOnlyFromAuthenticatedRoutes() {
        assertTrue(shouldRouteToPairingOnTokenLoss(Routes.ALBUMS))
        assertTrue(shouldRouteToPairingOnTokenLoss(Routes.SETTINGS))
        assertTrue(shouldRouteToPairingOnTokenLoss(Routes.photoGrid(1L, "A")))
        assertTrue(shouldRouteToPairingOnTokenLoss(Routes.slideshow(null, 0L)))
        assertFalse(shouldRouteToPairingOnTokenLoss(Routes.SERVER))
        assertFalse(shouldRouteToPairingOnTokenLoss(Routes.PAIRING))
        assertFalse(shouldRouteToPairingOnTokenLoss(null))
    }
}
