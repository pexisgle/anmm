package dev.pexisgle.anmm

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.pexisgle.anmm.ui.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NavigationTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var navigator: NavHostController

    @Composable
    private fun Graph() {
        navigator = rememberNavController()
        NavHost(navigator, startDestination = ScreenRoute.Task) {
            screenDestinations { screen ->
                var draft by rememberSaveable { mutableStateOf("") }
                Column {
                    Text(screen.key, Modifier.testTag("current-screen"))
                    TextField(draft, { draft = it }, Modifier.testTag("draft"))
                    Destination.entries.forEach { destination ->
                        Button(
                            onClick = {
                                navigator.navigate(destination.route) {
                                    popUpTo(navigator.graph.startDestinationId) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            modifier = Modifier.testTag("go-${destination.key}"),
                        ) {
                            Text(destination.title)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun everyDestinationUsesATypeSafeRouteAndReturnsToTask() {
        compose.setContent { AnmmTheme { Graph() } }
        Destination.entries.forEach { destination ->
            compose.runOnIdle { navigator.navigate(destination.route) }
            compose.onNodeWithTag("current-screen").assertTextEquals(destination.key)
            compose.runOnIdle { assertEquals(destination, navigator.currentDestination!!.screen()) }
        }
        compose.runOnIdle { navigator.popBackStack<ScreenRoute.Task>(inclusive = false) }
        compose.onNodeWithTag("current-screen").assertTextEquals("task")
    }

    @Test
    fun routeAndDraftRestoreAcrossSavedStateAndTabSwitches() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { AnmmTheme { Graph() } }
        compose.onNodeWithTag("go-report").performClick()
        compose.onNodeWithTag("draft").performTextInput("saved report")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("current-screen").assertTextEquals("report")
        compose.onNodeWithTag("draft").assertTextContains("saved report")
        compose.onNodeWithTag("go-alarm").performClick()
        compose.onNodeWithTag("go-report").performClick()
        compose.onNodeWithTag("draft").assertTextContains("saved report")
    }
}
