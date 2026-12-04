package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R

/** Back on a Compose drawer screen with state of its own: an open drawer closes first, then the screen's state, then Home. */
@RunWith(AndroidJUnit4::class)
class ComposeScreenBackDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun backClosesTheDrawerThenTheScreenStateThenGoesHome() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val screen = SearchingScreen()
            scenario.onActivity { it.displayFragment(screen) }
            settle()
            scenario.onActivity { it.binding.drawerLayout.open() }
            settle()
            back(scenario)
            scenario.onActivity {
                assertFalse("the drawer closes", it.binding.drawerLayout.isOpen)
                assertTrue("the search stays open", screen.searching)
                assertTrue(it.currentScreen() === screen)
            }
            back(scenario)
            scenario.onActivity {
                assertFalse("the search closes", screen.searching)
                assertTrue("the screen stays", it.currentScreen() === screen)
            }
            back(scenario)
            scenario.onActivity { assertTrue("Back goes Home", it.currentScreen() is ConfigurationFragment) }
        }
    }

    private fun back(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        Thread.sleep(800)
    }
}

/** A Compose screen with a search that is open until Back closes it. */
class SearchingScreen : ComposeToolbarFragment() {
    override val title = R.string.menu_about
    var searching by mutableStateOf(true)

    @Composable
    override fun Content(padding: PaddingValues) = ScreenBackHandler(searching) { searching = false }
}
