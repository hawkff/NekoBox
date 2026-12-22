package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.database.DataStore
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * The Nebula screen in Compose: the switch can only be turned on with a usable config and follows the stored setting,
 * the config row shows the certificate and picks a file that is checked before it is stored, and the local API opens
 * the screen as `nebula`. Configs are read by a stand-in, so no certificate is needed.
 */
@RunWith(AndroidJUnit4::class)
class NebulaScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val bundledRead = NebulaFragment.read
    private var savedEnabled = false
    private var savedConfig = ""

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedEnabled = DataStore.nebulaEnabled
        savedConfig = DataStore.nebulaConfig
        DataStore.nebulaEnabled = false
        DataStore.nebulaConfig = ""
        NebulaFragment.read = { if (it == USABLE) INFO else error("not a Nebula config") }
    }

    @After
    fun tearDown() {
        NebulaFragment.read = bundledRead
        DataStore.nebulaEnabled = savedEnabled
        DataStore.nebulaConfig = savedConfig
    }

    private val switch get() = compose.onNode(hasText(context.getString(R.string.nebula_enabled)) and isToggleable())

    private fun awaitText(text: String) = compose.waitUntil(5_000) { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    private fun open(scenario: ActivityScenario<MainActivity>) {
        settle()
        runBlocking { ApiUi.navigate("nebula") }
        settle()
        scenario.onActivity { assertTrue(it.currentScreen() is NebulaFragment) }
    }

    @Test
    fun withoutAConfigTheSwitchStaysOff() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            switch.assertIsOff().assertIsNotEnabled()
            compose.onNodeWithText(context.getString(R.string.nebula_config_none)).assertExists()
            compose.onNodeWithText(context.getString(R.string.nebula_networks)).assertDoesNotExist()
        }
    }

    @Test
    fun aConfigShowsItsCertificateAndNetworksAndTheSwitchFollowsTheStore() {
        DataStore.nebulaConfig = USABLE
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            val date = DateFormat.getDateInstance().format(Date(INFO.expires))
            // The stored config is read off the main thread.
            awaitText(context.getString(R.string.nebula_config_summary, INFO.name, INFO.address, date))
            compose.onNodeWithText("10.42.0.0/16, 192.168.50.0/24").assertExists()
            switch.assertIsOff().assertIsEnabled().performClick()
            compose.waitForIdle()
            assertTrue(DataStore.nebulaEnabled)
            switch.assertIsOn()
            // Another writer, such as the local API, turns it off: the screen shows it.
            DataStore.nebulaEnabled = false
            compose.waitUntil(5_000) { runCatching { switch.assertIsOff() }.isSuccess }
        }
    }

    @Test
    fun aStoredConfigThatNoLongerReadsCanStillBeTurnedOff() {
        DataStore.nebulaConfig = "unusable"
        DataStore.nebulaEnabled = true
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            awaitText(context.getString(R.string.nebula_config_none))
            switch.assertIsOn().assertIsEnabled().performClick()
            compose.waitForIdle()
            assertFalse(DataStore.nebulaEnabled)
            switch.assertIsOff().assertIsNotEnabled()
        }
    }

    @Test
    fun aPickedConfigIsStoredAndJoinedOnlyIfItReads() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            // One Nebula cannot use: it is refused with the reason, and nothing changes.
            pick("not a config")
            await("the refusal") { instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(context.getString(R.string.nebula_config_unusable))?.isNotEmpty() == true }
            instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
            settle()
            assertEquals("", DataStore.nebulaConfig)
            assertFalse(DataStore.nebulaEnabled)
            // A usable one is stored, and picking it means joining it.
            pick(USABLE)
            await("the config stored") { DataStore.nebulaConfig == USABLE }
            assertTrue(DataStore.nebulaEnabled)
            compose.waitUntil(5_000) { runCatching { switch.assertIsOn() }.isSuccess }
            awaitText(INFO.name)
        }
    }

    // Taps the config row while the system's document picker answers with a file holding [text].
    private fun pick(text: String) {
        val file = File(File(context.cacheDir, "share").apply { mkdirs() }, "nebula.yml").apply { writeText(text) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.cache", file)
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent) = if (intent.action == Intent.ACTION_OPEN_DOCUMENT) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri)) else null
        }
        instrumentation.addMonitor(picker)
        try {
            compose.onNode(hasText(context.getString(R.string.nebula_config)) and hasClickAction()).performClick()
            settle()
        } finally {
            instrumentation.removeMonitor(picker)
        }
    }

    private fun settle() {
        // The rule's clock drives Compose: the shell shows a screen once it has caught up.
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_200)
        instrumentation.waitForIdleSync()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            // The rule's clock drives Compose: what the shell shows comes as it catches up.
            compose.waitForIdle()
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }

    private companion object {
        const val USABLE = "usable Nebula config"

        // A year from the test's start, so it shows as valid.
        val INFO = NebulaInfo("laptop", "10.42.0.2/16", System.currentTimeMillis() + 365L * 24 * 3600 * 1000, listOf("10.42.0.0/16", "192.168.50.0/24"))
    }
}
