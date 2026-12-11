package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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
import xyz.nekobyte.nekobox.ui.compose.APP_BAR
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR

/**
 * The Connections screen in Compose: what it says while the service is off or reports nothing, the counts and rows of
 * what it reports, closed connections only when asked, the diagnostics setting, a row's details and the rules made
 * from it; the local API opens it as `connections`. The service is stood in for.
 */
@RunWith(AndroidJUnit4::class)
class ConnectionsScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val bundledRead = ConnectionsFragment.read
    private var savedDiagnostics = false

    // What the stand-in service reports: null while off; and whether the screen last asked for closed connections.
    @Volatile private var reported: List<JSONObject>? = null

    @Volatile private var askedClosed = false

    // What it reports instead, when set: a report as it arrives, read or not.
    @Volatile private var raw: String? = null

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedDiagnostics = DataStore.connectionDiagnostics
        DataStore.connectionDiagnostics = true
        ConnectionsFragment.read = { _, closed ->
            askedClosed = closed
            raw ?: reported?.filter { closed || it.optLong("end") == 0L }?.let { JSONArray(it).toString() }
        }
    }

    @After
    fun tearDown() {
        ConnectionsFragment.read = bundledRead
        DataStore.connectionDiagnostics = savedDiagnostics
    }

    private fun open(scenario: ActivityScenario<MainActivity>) {
        settle()
        runBlocking { ApiUi.navigate("connections") }
        settle()
        scenario.onActivity { assertTrue(it.currentScreen() is ConnectionsFragment) }
    }

    private fun awaitText(tag: String, text: String) = compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(tag) and hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun status(live: Int, closed: Int) = context.getString(R.string.connections_status_live, live, closed, context.getString(R.string.connections_status_on))

    @Test
    fun itSaysWhenThereIsNothingToList() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            awaitText(CONNECTIONS_EMPTY, context.getString(R.string.connections_empty_stopped))
            compose.onNodeWithTag(CONNECTIONS_STATUS).assertDoesNotExist()
            reported = emptyList()
            awaitText(CONNECTIONS_EMPTY, context.getString(R.string.connections_empty_running))
            awaitText(CONNECTIONS_STATUS, status(0, 0))
        }
    }

    @Test
    fun rowsShowWhatTheServiceReportsAndMakeRules() {
        reported = listOf(DOMAIN, ADDRESS, CLOSED)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            awaitText(CONNECTIONS_STATUS, status(2, 0))
            compose.onNodeWithText("example.com").assertExists()
            compose.onNodeWithText("198.51.100.7:443").assertExists()
            compose.onNodeWithText("old.example.org").assertDoesNotExist()
            assertFalse(askedClosed)

            // Closed connections only when asked.
            options()
            compose.onNodeWithText(context.getString(R.string.connections_show_closed)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("old.example.org")).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(askedClosed)
            awaitText(CONNECTIONS_STATUS, status(2, 1))

            // A domain's ⋮: rules for the domain and the app, none for an address it does not have.
            rowMenu("example.com")
            compose.onNodeWithText(context.getString(R.string.connections_rule_ip)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.connections_rule_domain)).assertExists()
            val app = started { compose.onNodeWithText(context.getString(R.string.connections_rule_app)).performClick() }
            assertEquals(RouteSettingsActivity::class.java.name, app?.component?.className)
            assertEquals("com.android.shell", app?.getStringExtra(RouteSettingsActivity.EXTRA_PACKAGE_NAME))

            // An address's row: its details, then Add rule offers a rule for the address, and one for the app.
            compose.onNode(hasText("198.51.100.7:443") and hasAnyAncestor(hasTestTag(CONNECTIONS_LIST))).performClick()
            settle()
            await("the details") { window()?.findAccessibilityNodeInfosByText("Destination: 198.51.100.7:443")?.isNotEmpty() == true }
            window()!!.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
            await("the rule choices") { window()?.findAccessibilityNodeInfosByText(context.getString(R.string.connections_rule_ip))?.isNotEmpty() == true }
            assertTrue(window()!!.findAccessibilityNodeInfosByText(context.getString(R.string.connections_rule_domain)).isEmpty())
            assertFalse(window()!!.findAccessibilityNodeInfosByText(context.getString(R.string.connections_rule_app)).isEmpty())
            val ip = started { window()!!.findAccessibilityNodeInfosByText(context.getString(R.string.connections_rule_ip)).single().performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            assertEquals("198.51.100.7", ip?.getStringExtra(RouteSettingsActivity.EXTRA_IP))
        }
    }

    // The setting as stored: another writer (the local API, a restore) changes it while the screen shows, and the
    // menu toggles from that. Both menu items say whether they are on.
    // A row's ⋮ stays with the connection it opened for: when the tracker updates it, the menu stays and its rules
    // come from that connection; when a new connection takes its id, the menu closes.
    @Test
    fun aRuleMenuStaysWithItsConnection() {
        reported = listOf(DOMAIN)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            awaitText(CONNECTIONS_STATUS, status(1, 0))
            rowMenu("example.com")
            compose.onNodeWithText(context.getString(R.string.connections_rule_app)).assertExists()
            // The same connection with more traffic: the menu stays and still makes the app's rule.
            reported = listOf(connection(1, 3_000, "93.184.216.34:443", domain = "example.com").put("upload", 9_999))
            SystemClock.sleep(3_000)
            val app = started { compose.onNodeWithText(context.getString(R.string.connections_rule_app)).performClick() }
            assertEquals("com.android.shell", app?.getStringExtra(RouteSettingsActivity.EXTRA_PACKAGE_NAME))
            // A new connection under the same id, as a restarted tracker numbers them again: the menu closes.
            rowMenu("example.com")
            reported = listOf(connection(1, 9_000, "203.0.113.5:443", domain = "other.example"))
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("other.example")).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.onNodeWithText(context.getString(R.string.connections_rule_domain)).assertDoesNotExist()
        }
    }

    @Test
    fun theDiagnosticsSettingFollowsTheStoreAndTogglesFromIt() {
        reported = emptyList()
        fun item(title: Int) = compose.onNode(hasText(context.getString(title)) and isToggleable())
        fun status(diagnostics: Boolean) = context.getString(R.string.connections_status_live, 0, 0, context.getString(if (diagnostics) R.string.connections_status_on else R.string.connections_status_off))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            awaitText(CONNECTIONS_STATUS, status(true))
            options()
            item(R.string.connection_diagnostics).assertIsOn()
            item(R.string.connections_show_closed).assertIsOff().performClick()
            compose.waitForIdle()

            DataStore.connectionDiagnostics = false
            awaitText(CONNECTIONS_STATUS, status(false))
            options()
            item(R.string.connections_show_closed).assertIsOn()
            item(R.string.connection_diagnostics).assertIsOff().performClick()
            compose.waitForIdle()
            assertTrue(DataStore.connectionDiagnostics)
            awaitText(CONNECTIONS_STATUS, status(true))
        }
    }

    // A report the screen cannot read, not a list or a connection without its id, says so; the next readable one shows
    // again. (An empty list is no connections: itSaysWhenThereIsNothingToList.)
    @Test
    fun anUnreadableReportSaysSoAndTheNextOneShows() {
        raw = "<html>not a list</html>"
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            awaitText(CONNECTIONS_EMPTY, context.getString(R.string.connections_unreadable))
            raw = null
            reported = listOf(DOMAIN)
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("example.com")).fetchSemanticsNodes().isNotEmpty() }
            reported = listOf(JSONObject())
            awaitText(CONNECTIONS_EMPTY, context.getString(R.string.connections_unreadable))
            scenario.onActivity { assertTrue(it.currentScreen() is ConnectionsFragment) }
            reported = listOf(DOMAIN)
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("example.com")).fetchSemanticsNodes().isNotEmpty() }
            awaitText(CONNECTIONS_STATUS, status(1, 0))
        }
    }

    private fun window() = instrumentation.uiAutomation.rootInActiveWindow

    private fun rowMenu(title: String) {
        compose.onNode(hasContentDescription(context.getString(R.string.more_options)) and hasAnyAncestor(hasTestTag(CONNECTION_ROW) and hasAnyDescendant(hasText(title))), useUnmergedTree = true).performClick()
        compose.waitForIdle()
    }

    // The bar's ⋮, with or without liquid glass.
    private fun options() = compose.onNode(hasContentDescription(context.getString(R.string.more_options)) and (hasAnyAncestor(hasTestTag(APP_BAR)) or hasAnyAncestor(hasTestTag(GLASS_BAR)))).performClick()

    // The intent of the first activity [act] starts, which the test answers instead of starting it; null for none.
    private fun started(act: () -> Unit): Intent? {
        var intent: Intent? = null
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(started: Intent): Instrumentation.ActivityResult? {
                if (started.component?.packageName != context.packageName) return null
                if (intent == null) intent = started
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            act()
            settle()
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        return intent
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
        fun connection(id: Long, start: Long, destination: String, domain: String = "", end: Long = 0L) = JSONObject()
            .put("id", id).put("start", start).put("end", end).put("network", "tcp").put("destination", destination).put("domain", domain)
            .put("package", "com.android.shell").put("uid", 2000).put("rule", "").put("outbound", "proxy").put("closeReason", if (end != 0L) "EOF" else "")
            .put("upload", 1024).put("download", 4096)

        val DOMAIN = connection(1, 3_000, "93.184.216.34:443", domain = "example.com")
        val ADDRESS = connection(2, 2_000, "198.51.100.7:443")
        val CLOSED = connection(3, 1_000, "203.0.113.9:80", domain = "old.example.org", end = 1_500)
    }
}
