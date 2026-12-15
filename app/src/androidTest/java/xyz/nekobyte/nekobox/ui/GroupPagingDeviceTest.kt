package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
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
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.animationsOn
import xyz.nekobyte.nekobox.ktx.applyDefaultValues

/** Swiping between groups on the profile list, with touches the way a finger sends them. */
@RunWith(AndroidJUnit4::class)
class GroupPagingDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var groups: List<Long>
    private var savedGroup = 0L

    @Before
    fun setUp() {
        // On a fresh device the launch asks for this, and the prompt would take the swipes.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedGroup = DataStore.selectedGroup
        // Two groups after any the device already has, each with a profile.
        groups = List(2) { index ->
            ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Paging ${index + 1}", userOrder = 1_000_000L + index)).also { id ->
                ProfileDatabase.proxyDao.addProxy(
                    ProxyEntity(groupId = id).putBean(
                        SOCKSBean().applyDefaultValues().apply {
                            name = "paging-${index + 1}"
                            serverAddress = "192.0.2.1"
                            serverPort = 1080
                        },
                    ),
                )
            }
        }
        DataStore.selectedGroup = groups[0]
    }

    @After
    fun tearDown() {
        for (id in groups) {
            ProfileDatabase.proxyDao.deleteAll(id)
            ProfileDatabase.groupDao.deleteById(id)
        }
        DataStore.selectedGroup = savedGroup
    }

    @Test
    fun aSwipeMovesBetweenGroupsButNotWhileSearching() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            lateinit var home: ConfigurationFragment
            scenario.onActivity { home = it.currentScreen() as ConfigurationFragment }
            val pager = home.requireView()

            // A drag that rests before lifting springs back and selects nothing.
            drag(pager, from = 0.8f, to = 0.55f, rest = true)
            assertEquals(groups[0], DataStore.selectedGroup)

            // A fling moves to the next group.
            drag(pager, from = 0.8f, to = 0.2f, rest = false)
            assertEquals(groups[1], DataStore.selectedGroup)

            // With the search open the pager stays put; closed, it pages again.
            compose.onShownNode(hasContentDescription(instrumentation.targetContext.getString(android.R.string.search_go))).performClick()
            settle()
            assertTrue(home.searchOpen)
            drag(pager, from = 0.2f, to = 0.8f, rest = false)
            assertEquals(groups[1], DataStore.selectedGroup)
            instrumentation.runOnMainSync { assertTrue(home.closeSearch()) }
            settle()
            drag(pager, from = 0.2f, to = 0.8f, rest = false)
            assertEquals(groups[0], DataStore.selectedGroup)
        }
    }

    @Test
    fun aSwipePagesBackAndOnlyOpensTheDrawerFromTheFirstTab() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            lateinit var activity: MainActivity
            lateinit var home: ConfigurationFragment
            scenario.onActivity {
                activity = it
                home = it.currentScreen() as ConfigurationFragment
                assertTrue(home.showGroup(groups[1]))
            }
            settle()
            val pager = home.requireView()

            // Past half the width: the page turns however fast the finger goes (each step waits for the window to draw).
            drag(pager, from = 0.3f, to = 0.95f, rest = false)
            assertEquals(groups[0], DataStore.selectedGroup)
            assertFalse(activity.drawerOpen)

            // On the first tab, whichever it is (Favorites, or a group the device has), nothing lies to the left.
            instrumentation.runOnMainSync { assertTrue(home.showGroup(home.tabIds.first())) }
            settle()
            drag(pager, from = 0.3f, to = 0.95f, rest = false)
            assertTrue(home.atFirstGroup)
            assertTrue(activity.drawerOpen)
            scenario.onActivity { it.closeDrawer() }
            settle()

            // The opposite swipe still reaches the next tab.
            drag(pager, from = 0.8f, to = 0.15f, rest = false)
            assertFalse(home.atFirstGroup)
            assertFalse(activity.drawerOpen)
        }
    }

    @Test
    fun aSwipeFromTheRightHalfOpensTheDrawerOnSettingsButAShortDragDoesNot() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.show(Destination.Settings) }
            settle()
            lateinit var settings: View
            scenario.onActivity { settings = it.currentScreen()!!.requireView() }
            drag(settings, from = 0.3f, to = 0.55f, rest = false, endY = 0.1f)
            scenario.onActivity { assertFalse(it.drawerOpen) }
            drag(settings, from = 0.6f, to = 0.65f, rest = true)
            scenario.onActivity { assertFalse(it.drawerOpen) }
            drag(settings, from = 0.6f, to = 0.94f, rest = false)
            scenario.onActivity { assertTrue(it.drawerOpen) }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            settle()
            scenario.onActivity {
                assertFalse(it.drawerOpen)
                assertTrue(it.currentScreen() is SettingsFragment)
            }
        }
    }

    @Test
    fun settingsPagesTrackTheDragAndCancelBackToTheSamePage() {
        val context = instrumentation.targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.show(Destination.Settings) }
            settle()
            val connection = hasText(context.getString(R.string.settings_connection)) and hasClickAction()
            compose.onShownNode(connection).performClick()
            settle()
            lateinit var view: View
            scenario.onActivity { view = it.currentScreen()!!.requireView() }
            val up = hasContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description))
            fun upLeft() = compose.onShownNode(up).fetchSemanticsNode().boundsInWindow.left
            val initial = upLeft()
            val density = view.resources.displayMetrics.density
            // Stay below both the fractional and the fixed Back thresholds on wide screens.
            val travel = minOf(view.width * 0.2f, 96f * density)
            drag(view, from = 0.25f, to = 0.25f + travel / view.width, rest = true) {
                if (context.animationsOn()) {
                    compose.waitForIdle()
                    assertEquals("page didn't track the finger", initial + travel, upLeft(), 4f * density)
                    compose.onNode(connection).assertExists()
                }
            }
            scenario.onActivity { assertFalse(it.drawerOpen) }
            assertEquals(initial, upLeft(), 1f)
            drag(view, from = 0.25f, to = 0.85f, rest = false)
            compose.onShownNode(connection).assertExists()
            scenario.onActivity { assertFalse(it.drawerOpen) }
            drag(view, from = 0.25f, to = 0.85f, rest = false)
            scenario.onActivity { assertTrue(it.drawerOpen) }
        }
    }

    @Test
    fun aSettingsShortcutReturnsToItsParentBeforeTheDrawer() {
        val context = instrumentation.targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun swipeBack() {
                settle()
                lateinit var view: View
                scenario.onActivity { view = it.currentScreen()!!.requireView() }
                drag(view, from = 0.25f, to = 0.85f, rest = false)
                scenario.onActivity {
                    assertFalse(it.drawerOpen)
                    assertEquals(listOf(Destination.Home, Destination.Settings), it.backStack.toList())
                }
            }
            scenario.onActivity { it.show(Destination.LocalApi) }
            swipeBack()
            compose.onShownNode(hasText(context.getString(R.string.settings_connection)) and hasClickAction()).performClick()
            settle()
            val lan = hasText(context.getString(R.string.connection_lan_shortcut)) and hasClickAction()
            compose.onShownNode(lan).performClick()
            swipeBack()
            compose.onShownNode(lan).assertExists()
            swipeBack()
            compose.onShownNode(hasContentDescription(context.getString(R.string.settings_search_hint))).performClick()
            val title = context.getString(R.string.dns_hosts)
            compose.onNodeWithTag(SETTINGS_SEARCH).performTextInput(title)
            compose.onShownNode(hasText(title) and hasClickAction() and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).performClick()
            compose.waitForIdle()
            scenario.onActivity { assertEquals(Destination.Dns, it.backStack.last()) }
            swipeBack()
            compose.onNodeWithTag(SETTINGS_SEARCH).assert(hasText(title))
            swipeBack()
            compose.onNodeWithTag(SETTINGS_SEARCH).assertDoesNotExist()
        }
    }

    @Test
    fun diagnosticsChildrenReturnToTheHubWithoutOpeningTheDrawer() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (child in listOf(Destination.Connections, Destination.Logs)) {
                scenario.onActivity { it.show(child) }
                settle()
                lateinit var view: View
                scenario.onActivity { view = it.currentScreen()!!.requireView() }
                drag(view, from = 0.3f, to = 0.38f, rest = false)
                scenario.onActivity { assertEquals(child, it.backStack.last()) }
                drag(view, from = 0.3f, to = 0.85f, rest = false)
                scenario.onActivity {
                    assertFalse(it.drawerOpen)
                    assertEquals(Destination.Diagnostics, it.backStack.last())
                }
            }
        }
    }

    @Test
    fun routingOpensTheDrawerFromSettingsButNotTheRulesTab() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.showRouting(options = false) }
            settle()
            lateinit var routing: View
            scenario.onActivity { routing = it.currentScreen()!!.requireView() }
            drag(routing, from = 0.25f, to = 0.8f, rest = false)
            scenario.onActivity {
                assertFalse(it.drawerOpen)
                it.showRouting(options = true)
            }
            settle()
            drag(routing, from = 0.25f, to = 0.8f, rest = false)
            scenario.onActivity { assertTrue(it.drawerOpen) }
        }
    }

    @Test
    fun backClosesAnOpenDrawerBeforeAnythingElse() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            lateinit var activity: MainActivity
            scenario.onActivity {
                activity = it
                it.openDrawer()
            }
            settle()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            settle()
            assertFalse(activity.drawerOpen)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)

            // On another screen too: the drawer closes and the screen stays.
            scenario.onActivity { it.show(Destination.Routing) }
            settle()
            scenario.onActivity { it.openDrawer() }
            settle()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            settle()
            scenario.onActivity {
                assertFalse(it.drawerOpen)
                assertTrue(it.currentScreen() is RouteFragment)
            }
        }
    }

    // The rule's clock drives Compose, the pager's settling too: what the test changed shows once it has caught up.
    private fun settle() {
        instrumentation.waitForIdleSync()
        Thread.sleep(800)
        compose.waitForIdle()
    }

    /** A drag across [view] in fractions of its size; with [rest] the finger stops before lifting. */
    private fun drag(view: View, from: Float, to: Float, rest: Boolean, endY: Float = 0.5f, beforeUp: () -> Unit = {}) {
        val location = IntArray(2)
        instrumentation.runOnMainSync { view.getLocationOnScreen(location) }
        val y = location[1] + view.height / 2f
        val start = location[0] + view.width * from
        val end = location[0] + view.width * to
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, fraction: Float = 1f) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y + view.height * (endY - 0.5f) * fraction, 0)
            instrumentation.sendPointerSync(event)
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN, start, 0f)
        for (step in 1..10) {
            Thread.sleep(10)
            send(MotionEvent.ACTION_MOVE, start + (end - start) * step / 10, step / 10f)
        }
        if (rest) {
            repeat(10) {
                Thread.sleep(60)
                send(MotionEvent.ACTION_MOVE, end)
            }
        }
        try {
            beforeUp()
        } finally {
            send(MotionEvent.ACTION_UP, end)
        }
        settle()
    }
}
