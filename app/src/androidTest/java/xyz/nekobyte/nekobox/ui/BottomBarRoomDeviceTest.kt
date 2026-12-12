package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore

/** The connect button and the stats bar show where they belong: off Settings while the user wants them on Home only, back on Home while connected. */
@RunWith(AndroidJUnit4::class)
class BottomBarRoomDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private var savedBottomBar = false

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedBottomBar = DataStore.showBottomBar
        DataStore.showBottomBar = true
    }

    @After
    fun tearDown() {
        DataStore.showBottomBar = savedBottomBar
    }

    @Test
    fun theConnectButtonStaysOffSettingsAfterTheScreenIsRecreated() {
        DataStore.showBottomBar = false
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.show(Destination.Settings) }
            instrumentation.waitForIdleSync()
            // A theme or glass change recreates the activity the same way.
            scenario.recreate()
            instrumentation.waitForIdleSync()
            Thread.sleep(1500)
            scenario.onActivity { activity ->
                assertFalse("the connect button shows over Settings", activity.findViewById<View>(R.id.orb_anchor).isShown || activity.bottomRoom.orbShown)
            }
        }
    }

    @Test
    fun theStatsBarComesBackOnHomeWhileConnected() {
        DataStore.showBottomBar = false
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            Thread.sleep(1500)
            val saved = DataStore.serviceState
            // Connected as far as the screens can tell; the stopped service sends no new state during the test.
            DataStore.serviceState = BaseService.State.Connected
            try {
                for (screen in listOf(Destination.Settings, Destination.Home)) {
                    scenario.onActivity { it.show(screen) }
                    instrumentation.waitForIdleSync()
                    Thread.sleep(1000)
                }
                scenario.onActivity { activity ->
                    assertTrue("the stats bar is slid away on Home", !activity.bottomRoom.statsHidden && activity.bottomRoom.statsSlide == 0f)
                }
            } finally {
                DataStore.serviceState = saved
            }
        }
    }
}
