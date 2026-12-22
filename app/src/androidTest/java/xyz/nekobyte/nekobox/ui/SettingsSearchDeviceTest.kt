package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ui.compose.Highlighted

/**
 * The search on the Settings hub finds a setting by its title, and its result opens the page at that setting. Closing
 * the search returns to the hub as it was; Back closes the search, then the page.
 */
@RunWith(AndroidJUnit4::class)
class SettingsSearchDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun settings(block: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        scenario.onActivity { it.show(Destination.Settings) }
        compose.waitForIdle()
        block(scenario)
    }

    private fun openSearch() = compose.onNodeWithContentDescription(context.getString(R.string.settings_search_hint)).performClick()

    private val search get() = compose.onNodeWithTag(SETTINGS_SEARCH)

    private fun inList(text: String) = hasText(text) and hasClickAction() and hasAnyAncestor(hasTestTag(SETTINGS_LIST))

    @Test
    fun aResultOpensItsPageWithTheSettingInView() = settings {
        openSearch()
        search.performTextInput("zzqx")
        compose.onNodeWithText(context.getString(R.string.settings_search_no_results)).assertIsDisplayed()
        // The last setting of its page, so the page has to scroll to it.
        val title = context.getString(R.string.gps_spoofing_lookup)
        search.performTextReplacement(title.uppercase())
        compose.onAllNodes(inList(title))[0].performClick()
        // The row that flashes, for a second, is the setting's own, and it is in view.
        val flashing = SemanticsMatcher.expectValue(Highlighted, true)
        compose.waitUntil(5_000) { compose.onAllNodes(flashing).fetchSemanticsNodes().isNotEmpty() }
        val row = compose.onNode(flashing).assert(hasText(title)).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val list = compose.onNodeWithTag(SETTINGS_LIST).fetchSemanticsNode().boundsInWindow
        assertTrue("the setting at $row is not in view in $list", row.top >= list.top && row.bottom <= list.bottom)
        // The search closed, a page has none, and the bar names the page with a way back.
        search.assertDoesNotExist()
        compose.onNode(hasContentDescription(context.getString(R.string.settings_search_hint))).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.settings_protection)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).assertIsDisplayed()
    }

    @Test
    fun theLanShortcutOpensRoutingAndReturnsToConnection() = settings { scenario ->
        val before = DataStore.bypassLan to DataStore.bypassLanInCore
        val title = context.getString(R.string.route_opt_bypass_lan)
        val shortcut = inList(title) and hasText(context.getString(R.string.connection_lan_shortcut))
        compose.onNode(inList(context.getString(R.string.settings_connection))).performClick()
        repeat(2) { visit ->
            compose.onNode(shortcut).assertIsDisplayed().performClick()
            val flashing = SemanticsMatcher.expectValue(Highlighted, true)
            compose.waitUntil(5_000) { compose.onAllNodes(flashing).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(flashing).assert(hasText(title)).assertIsDisplayed()
            scenario.onActivity { assertEquals(listOf(Destination.Home, Destination.Settings, Destination.Routing), it.backStack.toList()) }
            if (visit == 0) {
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            } else {
                scenario.recreate()
                compose.onNodeWithContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).performClick()
            }
            compose.waitForIdle()
            compose.onNode(shortcut).assertIsDisplayed()
            scenario.onActivity { assertEquals(listOf(Destination.Home, Destination.Settings), it.backStack.toList()) }
        }
        // The drawer opens the top, even though the shortcut left the list scrolled to Local network.
        scenario.onActivity { it.showRouting(options = true) }
        compose.waitForIdle()
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        scenario.onActivity { assertEquals(listOf(Destination.Home, Destination.Routing), it.backStack.toList()) }
        assertEquals(before, DataStore.bypassLan to DataStore.bypassLanInCore)
    }

    @Test
    fun dnsResultsOpenTheDrawerScreenAndBackAndUpReturnToTheQuery() = settings { scenario ->
        openSearch()
        val title = context.getString(R.string.dns_hosts)
        search.performTextInput(title)
        // Frame by frame: the page's black hole turns longer than the flash lasts, and idling would run past both.
        val result = compose.onAllNodes(inList(title))[0].assertExists()
        compose.mainClock.autoAdvance = false
        result.performClick()
        val flashing = SemanticsMatcher.expectValue(Highlighted, true) and hasText(title)
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodes(flashing).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(flashing).assertIsDisplayed()
        compose.mainClock.autoAdvance = true
        scenario.onActivity {
            assertTrue(it.currentScreen() is DnsFragment)
            assertEquals(listOf(Destination.Home, Destination.Settings, Destination.Dns), it.backStack.toList())
            it.onBackPressedDispatcher.onBackPressed()
        }
        compose.waitForIdle()
        search.assert(hasText(title)).assertIsDisplayed()
        compose.onNode(inList(title)).assertIsDisplayed()

        val dns = context.getString(R.string.cag_dns)
        search.performTextReplacement(dns)
        compose.onNode(inList(dns) and hasText(context.getString(R.string.settings_dns_summary))).performClick()
        compose.onNodeWithTag("dns_screen_mode").assertIsDisplayed()
        scenario.recreate()
        compose.onNodeWithContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).performClick()
        compose.waitForIdle()
        search.assert(hasText(dns)).assertIsDisplayed()
        scenario.onActivity { assertEquals(listOf(Destination.Home, Destination.Settings), it.backStack.toList()) }
    }

    @Test
    fun customResolverDraftSurvivesRotationWithoutSaving() = settings { scenario ->
        val before = DnsSettings.endpoint
        scenario.onActivity { it.show(Destination.Dns) }
        compose.onNodeWithTag("dns_resolver_${DnsSettings.ENDPOINT}").performClick()
        compose.onNodeWithTag("dns_resolver_custom").performClick()
        val address = "https://resolver.example/dns-query"
        val bootstrap = "192.0.2.12"
        compose.onNodeWithTag("dns_resolver_address").performTextReplacement(address)
        compose.onNodeWithTag("dns_resolver_bootstrap").performTextReplacement(bootstrap)
        scenario.recreate()
        compose.onNodeWithTag("dns_resolver_address").assert(hasText(address))
        compose.onNodeWithTag("dns_resolver_bootstrap").assert(hasText(bootstrap))
        assertEquals(before, DnsSettings.endpoint)
    }

    @Test
    fun dnsFromTheApiOpensOnHomeWithTheDrawerButton() = settings { scenario ->
        runBlocking { ApiUi.navigate("dns") }
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("dns_screen_mode")).fetchSemanticsNodes().isNotEmpty() }
        scenario.onActivity { assertEquals(listOf(Destination.Home, Destination.Dns), it.backStack.toList()) }
        compose.onNodeWithContentDescription(context.getString(R.string.open_menu)).performClick()
        compose.waitUntil(5_000) { compose.drawerItems().any { it.selected && it.label == context.getString(R.string.cag_dns) } }
    }

    @Test
    fun theSearchFindsLocalApiAndOpensItsScreen() = settings { scenario ->
        openSearch()
        val title = context.getString(R.string.menu_api)
        search.performTextInput(title)
        compose.onAllNodes(inList(title))[0].performClick()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        var stack = emptyList<Destination>()
        scenario.onActivity { stack = it.backStack.toList() }
        assertEquals(listOf(Destination.Home, Destination.Settings, Destination.LocalApi), stack)
    }

    // Split tunneling is found as its row, which opens the app list and leaves the setting as it was; Routing as its row,
    // which opens the drawer destination.
    @Test
    fun theSearchFindsSplitTunnelingAndRoutingAndOpensTheirScreens() = settings { scenario ->
        val proxyApps = DataStore.proxyApps
        openSearch()
        val split = context.getString(R.string.split_tunneling)
        search.performTextInput(split)
        var opened: Intent? = null
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(started: Intent): Instrumentation.ActivityResult? {
                if (started.component?.packageName == context.packageName) opened = started
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            compose.onAllNodes(inList(split))[0].performClick()
            compose.waitForIdle()
            instrumentation.waitForIdleSync()
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        assertEquals(SplitTunnelingActivity::class.java.name, opened?.component?.className)
        assertEquals(proxyApps, DataStore.proxyApps)

        openSearch()
        val routing = context.getString(R.string.menu_route)
        search.performTextInput(routing)
        compose.onAllNodes(inList(routing))[0].performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(ROUTE_TRAFFIC)).fetchSemanticsNodes().isNotEmpty() }
        scenario.onActivity { assertEquals(listOf(Destination.Home, Destination.Routing), it.backStack.toList()) }
    }

    // A blank search shows the hub: Split tunneling's row opens the app list and closes the search, as the other rows do,
    // so Back from the list returns to Settings with the search closed, and the next Back goes Home.
    @Test
    fun splitTunnelingsRowClosesABlankSearch() = settings { scenario ->
        val proxyApps = DataStore.proxyApps
        openSearch()
        search.assertIsDisplayed()
        compose.onNode(hasText(context.getString(R.string.split_tunneling)) and hasClickAction() and SemanticsMatcher.keyNotDefined(SemanticsProperties.Role) and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).performClick()
        awaitResumed { it is SplitTunnelingActivity }
        assertEquals(proxyApps, DataStore.proxyApps)
        // Back on the list itself: a key event could go to the keyboard the search left open instead.
        instrumentation.runOnMainSync { (ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single() as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
        awaitResumed { it is MainActivity }
        compose.waitForIdle()
        search.assertDoesNotExist()
        scenario.onActivity { assertTrue(it.currentScreen() is SettingsFragment) }
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        scenario.onActivity { assertEquals(listOf(Destination.Home), it.backStack.toList()) }
    }

    private fun awaitResumed(condition: (Activity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var resumed: Activity? = null
            instrumentation.runOnMainSync { resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }
            if (resumed?.let(condition) == true) return
            SystemClock.sleep(100)
        }
        throw AssertionError("the expected screen did not resume")
    }

    @Test
    fun clearingTheSearchKeepsTheHubInPlaceAndAPageOpenedWhileItIsOpenTakesOneBack() = settings { scenario ->
        val hub = SettingsPages.hubRows(context)
        val last = hub.last().title
        compose.onNodeWithTag(SETTINGS_LIST).performScrollToIndex(hub.lastIndex)
        compose.waitForIdle()
        val place = compose.onNode(inList(last)).fetchSemanticsNode().boundsInWindow.top
        openSearch()
        search.performTextInput("dns")
        compose.waitForIdle()
        search.performTextClearance()
        compose.waitForIdle()
        assertEquals("the hub lost its place", place, compose.onNode(inList(last)).fetchSemanticsNode().boundsInWindow.top)
        // The search is still open, blank, when a hub row opens its page; the page closes it.
        search.assertIsDisplayed()
        compose.onNode(inList(last)).performClick()
        compose.waitForIdle()
        search.assertDoesNotExist()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        // One Back returns to the hub, the search closed.
        compose.onNodeWithText(context.getString(R.string.settings)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.settings_search_hint)).assertIsDisplayed()
        search.assertDoesNotExist()
        scenario.onActivity { assertTrue(it.currentScreen() is SettingsFragment) }
    }

    @Test
    fun backClosesTheSearchThenThePageThenGoesHome() = settings { scenario ->
        compose.onNode(inList(context.getString(R.string.settings_appearance))).performClick()
        compose.waitForIdle()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        openSearch()
        search.assertIsDisplayed()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        search.assertDoesNotExist()
        scenario.onActivity { assertTrue(it.currentScreen() is SettingsFragment) }
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        scenario.onActivity { assertTrue("Back goes Home", it.currentScreen() is ConfigurationFragment) }
    }
}
