package campus.cats

import android.content.Context
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NavigationRootTest {
    @Test
    fun tabSwitchRestoresTheRootWithoutReopeningItsChild() = withNavigation { nav ->
        nav.open("me")
        val meEntry = nav.currentBackStackEntry?.id
        nav.open("drafts")
        nav.open("atlas")
        nav.open("me")
        assertEquals("me", nav.currentDestination?.route)
        assertEquals(meEntry, nav.currentBackStackEntry?.id)
        nav.open("drafts")
        nav.open("me")
        assertEquals("me", nav.currentDestination?.route)

        nav.open("capture")
        val captureEntry = nav.currentBackStackEntry?.id
        nav.open("home")
        assertEquals("home", nav.currentDestination?.route)
        nav.open("capture")
        assertEquals("capture", nav.currentDestination?.route)
        assertEquals(captureEntry, nav.currentBackStackEntry?.id)
    }

    @Test
    fun systemBackReturnsToTheEntryThatOpenedTheDetail() = withNavigation { nav ->
        nav.open("atlas")
        nav.open("cat/1")
        assertEquals("cat/{id}", nav.currentDestination?.route)
        nav.popBackStack()
        assertEquals("atlas", nav.currentDestination?.route)
        nav.open("home")
        nav.open("cat/1")
        nav.popBackStack()
        assertEquals("home", nav.currentDestination?.route)
    }

    private fun withNavigation(check: (NavHostController) -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val nav = NavHostController(context)
            nav.navigatorProvider.addNavigator(ComposeNavigator())
            nav.graph = nav.createGraph(startDestination = "home") {
                composable("home") {}
                composable("atlas") {}
                composable("capture") {}
                composable("me") {}
                composable("drafts") {}
                composable("cat/{id}") {}
            }
            check(nav)
        }
    }
}
