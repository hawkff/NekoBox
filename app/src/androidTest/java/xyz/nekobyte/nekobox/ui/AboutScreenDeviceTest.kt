package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Instrumentation
import android.content.Context
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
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
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.compose.APP_BAR
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
import xyz.nekobyte.nekobox.widget.CheckCat

/**
 * About reads as a colophon: the version and core, the project's pages, and the cat closing the page. Drawn in Compose
 * inside the View shell: its bar opens the View drawer, Back goes Home, and with the connect button shown on every
 * screen the page ends above it.
 */
@RunWith(AndroidJUnit4::class)
class AboutScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var savedBottomBar = false
    private var savedGlass = false

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedBottomBar = DataStore.showBottomBar
        savedGlass = DataStore.liquidGlass
    }

    @After
    fun tearDown() {
        DataStore.showBottomBar = savedBottomBar
        DataStore.liquidGlass = savedGlass
    }

    private fun about(block: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        scenario.onActivity { it.show(Destination.About) }
        compose.waitForIdle()
        block(scenario)
    }

    @Test
    fun thePageNamesWhatTheAppRunsOnAndWhereTheProjectLives() = about { scenario ->
        compose.onNodeWithText(context.getString(R.string.about_edition, NekoBox.appVersionNameForDisplay)).assertIsDisplayed()
        compose.onNode(SemanticsMatcher("the core's version") { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith("sing-box ") } }).assertExists()
        compose.onNodeWithText(context.getString(R.string.app_name)).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        // Background use is reached from a keyboard too: the line while it is allowed, else the button that asks.
        val allowed = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
        compose.onNodeWithText(context.getString(if (allowed) R.string.about_background_allowed else R.string.about_background_allow)).assertHasClickAction()
        // Each page says it leaves the app.
        for (page in listOf(R.string.github, R.string.about_releases, R.string.license)) {
            compose.onNode(hasContentDescription(context.getString(R.string.about_opens_browser, context.getString(page))) and hasClickAction()).assertExists()
        }
        // The cat closes the page, content by its ramen, and TalkBack passes it by.
        scenario.onActivity {
            val cat = findCat(it.window.decorView)!!
            assertEquals(CheckCat.Pose.CONTENT, cat.pose)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, cat.importantForAccessibility)
        }
        // At the end of the page, the cat is in view.
        compose.onNodeWithTag(ABOUT_PAGE).performTouchInput { repeat(3) { swipeUp() } }
        compose.onNodeWithTag(ABOUT_CAT).assertIsDisplayed()
    }

    /** Not tapped: the links open the browser. AboutIssueLinksTest checks where they lead. */
    @Test
    fun theIssueRowsShowTheirLabelsAndOpenTheBrowser() = about {
        for (row in listOf(R.string.about_report_bug, R.string.about_request_feature)) {
            val label = context.getString(row)
            compose.onNode(hasText(label) and hasContentDescription(context.getString(R.string.about_opens_browser, label))).assertHasClickAction()
        }
    }

    @Test
    fun theBarOpensTheDrawerAndBackGoesHome() = about { scenario ->
        compose.onNodeWithContentDescription(context.getString(R.string.open_menu)).assertHasClickAction().performClick()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        scenario.onActivity { assertTrue("the drawer opens", it.drawerOpen) }
        // Back closes the drawer first, and leaves About on show.
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        scenario.onActivity {
            assertFalse(it.drawerOpen)
            assertTrue(it.currentScreen() is AboutFragment)
        }
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        scenario.onActivity { assertTrue("Back goes Home", it.currentScreen() is ConfigurationFragment) }
    }

    // The orb waits for a pause in scrolling before growing back; Compose can be idle during that pause.
    private fun awaitOrb() {
        compose.waitUntil(2_000) {
            val orb = compose.onNodeWithTag(ORB, useUnmergedTree = true).fetchSemanticsNode()
            orb.size.height > 0 && orb.boundsInWindow.height >= orb.size.height - 1f
        }
    }

    @Test
    fun thePageEndsAboveTheConnectButton() {
        DataStore.showBottomBar = true
        about { scenario ->
            compose.onNodeWithTag(ABOUT_PAGE).performTouchInput { repeat(3) { swipeUp() } }
            compose.waitForIdle()
            instrumentation.waitForIdleSync()
            awaitOrb()
            compose.onNodeWithTag(ABOUT_CAT).assertIsDisplayed()
            val cat = compose.onNodeWithTag(ABOUT_CAT).fetchSemanticsNode().boundsInWindow
            scenario.onActivity {
                val button = it.findViewById<View>(R.id.orb_anchor)
                assertTrue("the connect button shows", button.isShown)
                val top = IntArray(2).also { at -> button.getLocationInWindow(at) }[1]
                assertTrue("the cat ends at ${cat.bottom}, under the button at $top", cat.bottom <= top)
            }
        }
    }

    /** The background-use tap asks for what is true at the tap, even when the page still shows an older state. */
    @Test
    fun backgroundUseOpensTheScreenForTheCurrentExemption() {
        val packageName = context.packageName
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wasAllowed = power.isIgnoringBatteryOptimizations(packageName)
        fun exempt(on: Boolean) = shell("cmd deviceidle whitelist ${if (on) "+" else "-"}$packageName")
        exempt(false)
        val monitor = Instrumentation.ActivityMonitor(IntentFilter(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), null, true)
        instrumentation.addMonitor(monitor)
        try {
            about {
                // The page shows the restricted state; the exemption is then granted outside the app.
                compose.onNodeWithText(context.getString(R.string.about_background_allow)).assertIsDisplayed()
                exempt(true)
                Thread.sleep(500)
                assertTrue(power.isIgnoringBatteryOptimizations(packageName))
                compose.onNodeWithText(context.getString(R.string.about_background_allow)).performClick()
                instrumentation.waitForIdleSync()
                // The list of exemptions opens, not the request for one already granted.
                assertEquals(1, monitor.hits)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            exempt(wasAllowed)
        }
    }

    /**
     * The drawer still gets the window insets when the activity comes back on About (a theme change recreates it):
     * before Android 11 a screen that consumed them would end their dispatch ahead of the drawer.
     */
    @Test
    fun theDrawerKeepsItsInsetsAfterAboutIsRestored() = about { scenario ->
        scenario.recreate()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        var statusBar = 0
        scenario.onActivity {
            assertTrue(it.currentScreen() is AboutFragment)
            statusBar = ViewCompat.getRootWindowInsets(it.window.decorView)!!.getInsets(WindowInsetsCompat.Type.systemBars()).top
            it.openDrawer()
        }
        assertTrue(statusBar > 0)
        compose.waitForIdle()
        // The drawer's first item starts below the status bar.
        val first = compose.onAllNodes(hasAnyAncestor(hasTestTag(DRAWER)) and hasClickAction())[0].fetchSemanticsNode().boundsInWindow.top
        assertTrue("the drawer's first item at $first is under the status bar of $statusBar", first >= statusBar)
    }

    /** Connected, the stats bar shows under the connect button; scrolled to its end without hiding it, the page ends above both. */
    @Test
    fun thePageEndsAboveTheShownStatsBar() {
        DataStore.showBottomBar = true
        val saved = DataStore.serviceState
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                // After start-up has shown the stopped state, connected as far as the screens can tell; the stopped
                // service sends no new state during the test. Home shows the stats bar again.
                instrumentation.waitForIdleSync()
                Thread.sleep(1500)
                DataStore.serviceState = BaseService.State.Connected
                for (screen in listOf(Destination.Settings, Destination.Home, Destination.About)) {
                    scenario.onActivity { it.show(screen) }
                    compose.waitForIdle()
                    instrumentation.waitForIdleSync()
                    Thread.sleep(1000)
                }
                // Faked, the connected state does not let the bar hide on scroll: it stays while the page goes to its end.
                compose.onNodeWithTag(ABOUT_PAGE).performTouchInput { repeat(3) { swipeUp() } }
                compose.waitForIdle()
                awaitOrb()
                compose.onNodeWithTag(ABOUT_CAT).assertIsDisplayed()
                val cat = compose.onNodeWithTag(ABOUT_CAT).fetchSemanticsNode().boundsInWindow
                scenario.onActivity { assertTrue("the stats bar shows", !it.bottomRoom.statsHidden && it.bottomRoom.statsSlide == 0f) }
                for (tag in listOf(STATS, ORB)) {
                    val top = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow.top
                    assertTrue("the cat ends at ${cat.bottom}, under $tag at $top", cat.bottom <= top)
                }
            }
        } finally {
            DataStore.serviceState = saved
        }
    }

    @Test
    fun withLiquidGlassTheContentScrollsBeneathAFloatingBar() {
        // Larger text and the connect button's room make the page long enough to scroll on any phone.
        val fontScale = shell("settings get system font_scale").decodeToString().trim().takeIf { it.toFloatOrNull() != null }
        shell("settings put system font_scale 1.3")
        DataStore.showBottomBar = true
        try {
            for (glass in listOf(false, true)) {
                DataStore.liquidGlass = glass
                GlassRecordings().use { recordings ->
                    about { scenario ->
                        val page = compose.onNodeWithTag(ABOUT_PAGE).fetchSemanticsNode().boundsInWindow
                        compose.onNodeWithText(context.getString(R.string.menu_about)).assertIsDisplayed()
                        if (!glass) {
                            val bar = compose.onNodeWithTag(APP_BAR).fetchSemanticsNode().boundsInWindow
                            assertEquals("the page starts below the bar", bar.bottom, page.top)
                            return@about
                        }
                        // The page fills the screen from the top, and its first line starts below the bar.
                        assertEquals(0f, page.top)
                        val bar = compose.onNodeWithTag(GLASS_BAR).fetchSemanticsNode().boundsInWindow
                        val fade = context.resources.getDimension(R.dimen.glass_edge_fade)
                        val name = context.getString(R.string.app_name)
                        val before = compose.onNodeWithText(name).fetchSemanticsNode().boundsInWindow
                        assertTrue("the title at ${before.top} sits under the bar ending at ${bar.bottom}", before.top >= bar.bottom - fade)
                        compose.onNodeWithTag(ABOUT_PAGE).performTouchInput { swipeUp() }
                        compose.waitForIdle()
                        instrumentation.waitForIdleSync()
                        awaitOrb()
                        // The page moved up beneath the floating bar, which stays.
                        val after = compose.onNodeWithText(name).fetchSemanticsNode().boundsInWindow
                        assertTrue("the title moved from ${before.top} to ${after.top}, under the bar ending at ${bar.bottom}", after.top < before.top && after.top < bar.bottom)
                        compose.onNodeWithTag(GLASS_BAR).assertIsDisplayed()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            scenario.onActivity {
                                val frost = it.shellGlass?.frost
                                // On Android 13+ About records the window's glass, which the connect button shows too.
                                assertTrue("the window's glass did not frost the page", frost != null)
                                assertTrue("About did not record the window's glass", recordings[Destination.About] > 0L)
                                assertTrue("the frost does not reach the connect button", frost!!.bottomFrom.isFinite())
                            }
                        }
                    }
                }
            }
        } finally {
            // The scale the device had before; unset means the system default.
            shell(if (fontScale == null) "settings delete system font_scale" else "settings put system font_scale $fontScale")
        }
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun findCat(view: View): CheckCat? = view as? CheckCat ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::findCat)
}
