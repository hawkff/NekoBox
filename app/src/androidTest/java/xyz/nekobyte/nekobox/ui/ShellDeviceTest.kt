package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.BackEventCompat
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiSettings
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.Destination.Diagnostics
import xyz.nekobyte.nekobox.ui.Destination.Groups
import xyz.nekobyte.nekobox.ui.Destination.Home
import xyz.nekobyte.nekobox.ui.Destination.LocalApi
import xyz.nekobyte.nekobox.ui.Destination.Logs
import xyz.nekobyte.nekobox.ui.Destination.Settings
import xyz.nekobyte.nekobox.utils.Theme
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The main window's shell: Back takes one step at a time (the drawer, the screen's own state, the back stack, then the
 * task leaves), its gesture previews only that step and a cancel leaves the screen as it was, a screen off the top of
 * the stack keeps its state through recreation, an import link asks until it is answered and then not again, and work
 * Home started goes on while another screen shows. Process death is checked outside the instrumentation, which runs in
 * the app's own process.
 */
@RunWith(AndroidJUnit4::class)
class ShellDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // Fixture names of this run, so leftovers of another run are never taken for this one's.
    private val run = SystemClock.elapsedRealtimeNanos().toString(36)
    private val groups = mutableListOf<Long>()
    private var savedGroup = 0L

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedGroup = DataStore.selectedGroup
    }

    @After
    fun tearDown() {
        DataStore.selectedGroup = savedGroup
        for (group in groups) {
            ProfileDatabase.proxyDao.deleteAll(group)
            ProfileDatabase.groupDao.deleteById(group)
        }
    }

    @Test
    fun backClosesTheDrawerThenTheScreensStateThenPopsThenLeaves() = launch { scenario ->
        scenario.onActivity { it.show(Settings) }
        settle()
        openSettingsSearch()
        scenario.onActivity { it.openDrawer() }
        settle()
        assertTrue(onMain(scenario) { it.drawerOpen })

        back(scenario)
        assertFalse("the drawer closes", onMain(scenario) { it.drawerOpen })
        assertTrue("the search stays", searchOpen())
        assertEquals(listOf(Home, Settings), stack(scenario))

        back(scenario)
        assertFalse("the search closes", searchOpen())
        assertEquals(listOf(Home, Settings), stack(scenario))

        // A page of Settings closes before Settings goes.
        settingsRow(R.string.settings_appearance).performClick()
        settle()
        back(scenario)
        compose.onNode(settingsRowMatcher(context.getString(R.string.settings_appearance))).assertExists()
        assertEquals(listOf(Home, Settings), stack(scenario))

        // Local API, pushed on Settings: its bar goes back up, as Back does.
        compose.onNodeWithTag(SETTINGS_LIST).performScrollToNode(settingsRowMatcher(context.getString(R.string.menu_api)))
        settingsRow(R.string.menu_api).performClick()
        settle()
        assertEquals(listOf(Home, Settings, LocalApi), stack(scenario))
        assertTrue(onMain(scenario) { it.currentScreen() is LocalApiFragment })
        compose.onNodeWithContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).assertExists()
        // The drawer marks the screen it is pushed on; Routing is a screen of Settings, not of the drawer.
        scenario.onActivity { it.openDrawer() }
        settle()
        assertEquals(listOf(context.getString(R.string.settings)), compose.drawerItems().filter { it.selected }.map { it.label })
        assertFalse(context.getString(R.string.menu_route) in compose.drawerItems().map { it.label })
        scenario.onActivity { it.closeDrawer() }
        settle()

        back(scenario)
        assertEquals(listOf(Home, Settings), stack(scenario))
        assertTrue(onMain(scenario) { it.currentScreen() is SettingsFragment })

        back(scenario)
        assertEquals(listOf(Home), stack(scenario))
        assertTrue(onMain(scenario) { it.currentScreen() is ConfigurationFragment })

        // Home is the root: Back leaves the task, which stays as it was.
        back(scenario)
        await("the task leaves") { scenario.state == Lifecycle.State.CREATED }
    }

    @Test
    fun theBackGesturePreviewsOnlyTheStepItRunsAndACancelChangesNothing() = launch { scenario ->
        scenario.onActivity { it.show(Logs) }
        settle()
        assertEquals(listOf(Home, Diagnostics, Logs), stack(scenario))

        // A pop: the screen under it shows while the gesture goes on; cancelled, all stays.
        gesture(scenario)
        assertTrue("the preview shows Diagnostics", hubComposed())
        scenario.onActivity { it.onBackPressedDispatcher.dispatchOnBackCancelled() }
        settle()
        assertFalse(hubComposed())
        assertEquals(listOf(Home, Diagnostics, Logs), stack(scenario))
        assertTrue(onMain(scenario) { it.currentScreen() is LogcatFragment })

        // Let go: one step.
        gesture(scenario)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
        assertEquals(listOf(Home, Diagnostics), stack(scenario))
        assertTrue(onMain(scenario) { it.currentScreen() is DiagnosticsFragment })

        // The drawer open: the gesture closes it, Home does not show beneath.
        scenario.onActivity { it.openDrawer() }
        settle()
        gesture(scenario)
        assertNotEquals("Home shows under the drawer's gesture", Lifecycle.State.RESUMED, homeState(scenario))
        scenario.onActivity { it.onBackPressedDispatcher.dispatchOnBackCancelled() }
        settle()
        assertTrue("a cancel leaves the drawer open", onMain(scenario) { it.drawerOpen })
        gesture(scenario)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
        assertFalse(onMain(scenario) { it.drawerOpen })
        assertEquals(listOf(Home, Diagnostics), stack(scenario))

        // The screen's own state: the search closes, Home does not show beneath.
        scenario.onActivity { it.show(Settings) }
        settle()
        openSettingsSearch()
        gesture(scenario)
        assertNotEquals("Home shows under the search's gesture", Lifecycle.State.RESUMED, homeState(scenario))
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
        assertFalse(searchOpen())
        assertEquals(listOf(Home, Settings), stack(scenario))
    }

    @Test
    fun theBackGesturesPreviewShowsTheScreenUnderneathWithoutResumingIt() = launch { scenario ->
        scenario.onActivity { it.show(Groups) }
        settle()
        // Home shows under the gesture, started only: what it starts on resuming waits for the Back itself.
        gesture(scenario)
        assertTrue("the preview shows Home", onMain(scenario) { it.supportFragmentManager.findFragmentByTag(Home.toString())?.view?.isAttachedToWindow == true })
        assertEquals(Lifecycle.State.STARTED, homeState(scenario))
        scenario.onActivity { it.onBackPressedDispatcher.dispatchOnBackCancelled() }
        settle()
        assertEquals(Lifecycle.State.STARTED, homeState(scenario))
        assertEquals(listOf(Home, Groups), stack(scenario))
        // Let go: Home is on top, and resumes.
        gesture(scenario)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
        assertEquals(listOf(Home), stack(scenario))
        assertEquals(Lifecycle.State.RESUMED, homeState(scenario))
    }

    /**
     * A screen on its way out is not drawn once its exit has faded: a Back during the switch, or a Back gesture let go
     * of after it faded, brings it back drawn as before.
     */
    @Test
    fun aScreenFadedOutOnItsWayIsDrawnAgainWhenBackBringsItBack() {
        // Twenty times slower: under Logs coming in (220 ms), Diagnostics has faded out (150 ms) between 3 and 4.4 s.
        val scale = shell("settings get global animator_duration_scale").trim().takeIf { it.toFloatOrNull() != null }
        shell("settings put global animator_duration_scale 20")
        try {
            launch { scenario ->
                scenario.onActivity { it.show(Diagnostics) }
                settleSlowed()
                val shown = screenTop()

                scenario.onActivity { it.show(Logs) }
                SystemClock.sleep(3_700)
                back(scenario)
                settleSlowed()
                assertEquals(listOf(Home, Diagnostics), stack(scenario))
                assertSameTop("Diagnostics after a Back during the switch", shown)

                // Half of the fade through to Home: Diagnostics' own fade (60 of 200 ms) is over; then let go of.
                gesture(scenario)
                scenario.onActivity { it.onBackPressedDispatcher.dispatchOnBackCancelled() }
                settleSlowed()
                assertEquals(listOf(Home, Diagnostics), stack(scenario))
                assertSameTop("Diagnostics after a cancelled Back gesture", shown)
            }
        } finally {
            shell("settings put global animator_duration_scale ${scale ?: "1"}")
        }
    }

    @Test
    fun backClosesHomesSearchWithAQueryFirst() = launch { scenario ->
        compose.onShownNode(hasContentDescription(context.getString(android.R.string.search_go))).performClick()
        compose.onNodeWithTag(HOME_SEARCH).performTextInput("Shell test $run")
        settle()
        assertTrue(onMain(scenario) { (it.currentScreen() as ConfigurationFragment).searchOpen })
        assertEquals(BackStep.SCREEN, onMain(scenario) { it.backStep })
        back(scenario)
        assertFalse("the search stays", onMain(scenario) { (it.currentScreen() as ConfigurationFragment).searchOpen })
        assertEquals(listOf(Home), stack(scenario))
        assertEquals("the task left", Lifecycle.State.RESUMED, scenario.state)
    }

    @Test
    fun aScreenUnderAnotherKeepsItsStateThroughRecreation() = launch { scenario ->
        scenario.onActivity { it.show(Settings) }
        settle()
        settingsRow(R.string.settings_appearance).performClick()
        settle()
        // Settings goes off screen with its page open, under Local API.
        scenario.onActivity { it.show(LocalApi) }
        settle()
        // A theme change recreates the activity the same way.
        scenario.recreate()
        settle()
        assertEquals(listOf(Home, Settings, LocalApi), stack(scenario))
        assertTrue(onMain(scenario) { it.currentScreen() is LocalApiFragment })
        back(scenario)
        assertTrue(onMain(scenario) { it.currentScreen() is SettingsFragment })
        // The page is open again, its title in the bar with the way back to the hub.
        compose.onNode(hasText(context.getString(R.string.settings_appearance)) and !hasAnyAncestor(hasTestTag(SETTINGS_LIST))).assertExists()
        compose.onNodeWithContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).assertExists()
    }

    // A window saved before Routing moved into Settings: its stack [Home, Routing], and its Routing screen built without
    // the mark of a pushed screen, come back as Settings' screen, whose bar's button goes up to Settings.
    @Test
    fun aRoutingStackSavedBeforeItMovedIntoSettingsComesBackUnderSettings() = launch { scenario ->
        scenario.onActivity { it.show(Destination.Routing) }
        settle()
        scenario.onActivity {
            it.backStack.remove(Settings)
            it.currentScreen()!!.arguments!!.remove(ComposeToolbarFragment.PUSHED)
        }
        settle()
        assertEquals(listOf(Home, Destination.Routing), stack(scenario))
        scenario.recreate()
        settle()
        assertEquals(listOf(Home, Settings, Destination.Routing), stack(scenario))
        assertTrue(onMain(scenario) { (it.currentScreen() as RouteFragment).pushed })
        compose.onNodeWithContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).performClick()
        settle()
        assertEquals(listOf(Home, Settings), stack(scenario))
        assertTrue(onMain(scenario) { it.currentScreen() is SettingsFragment })
    }

    @Test
    fun anImportLinkActsOnceColdOrWarm() {
        val subscription = "Shell test subscription $run"
        val link = Uri.Builder().scheme("sn").authority("subscription").appendQueryParameter("url", "https://sub.invalid/$run").appendQueryParameter("name", subscription).build()
        launch(Intent(Intent.ACTION_VIEW, link, context, MainActivity::class.java)) { scenario ->
            // Cold: Groups opens with the question. The question is told by its message: the name shows on the screens too.
            val askedSubscription = context.getString(R.string.subscription_import_message, subscription)
            awaitDialog(askedSubscription)
            assertEquals(listOf(Home, Groups), stack(scenario))
            // Recreated before an answer, the question comes back; answered, it does not.
            scenario.recreate()
            settle()
            awaitDialog(askedSubscription)
            dialogButton("android:id/button2")
            // Recreated, the link is not taken again.
            scenario.recreate()
            settle()
            assertFalse("the import asked again", dialogShows(askedSubscription))
            assertEquals(listOf(Home, Groups), stack(scenario))
            assertTrue(ProfileDatabase.groupDao.allGroups().none { it.name == subscription })

            // Warm: another link while the window shows (a profile link opens the import preview: ImportPreviewDeviceTest).
            val warm = "Shell test warm subscription $run"
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.Builder().scheme("sn").authority("subscription").appendQueryParameter("url", "https://sub.invalid/w$run").appendQueryParameter("name", warm).build())
                    .setClass(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            val askedWarm = context.getString(R.string.subscription_import_message, warm)
            awaitDialog(askedWarm)
            dialogButton("android:id/button2")
            scenario.recreate()
            settle()
            assertFalse("the import asked again", dialogShows(askedWarm))
            assertTrue(ProfileDatabase.groupDao.allGroups().none { it.name == warm })
        }
    }

    @Test
    fun aTestHomeStartedFinishesWhileAnotherScreenShows() {
        // A port that takes two connections and then lets the rest time out: the test outlasts the visit elsewhere.
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val savedConcurrency = DataStore.connectionTestConcurrent
        val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Shell test servers $run", userOrder = 1_000_000L)).also(groups::add)
        repeat(4) { index ->
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group, userOrder = index + 1L).putBean(
                    SOCKSBean().applyDefaultValues().apply {
                        name = "Shell test $run ${index + 1}"
                        serverAddress = "127.0.0.1"
                        serverPort = server.localPort
                    },
                ),
            )
        }
        DataStore.selectedGroup = group
        DataStore.connectionTestConcurrent = 1
        try {
            launch { scenario ->
                lateinit var home: ConfigurationFragment
                // The test starts and Home is left in one step on the main thread: it runs while Settings shows.
                scenario.onActivity {
                    home = it.currentScreen() as ConfigurationFragment
                    home.pingTest(false)
                    it.show(Settings)
                }
                settle()
                assertTrue(onMain(scenario) { it.currentScreen() is SettingsFragment })
                await("the test's end", 30_000) { !DataStore.runningTest }
                scenario.onActivity { it.show(Home) }
                settle()
                assertSame("Home was built anew", home, onMain(scenario) { it.currentScreen() })
                assertTrue("a profile kept no result", ProfileDatabase.proxyDao.getByGroup(group).all { it.status != 0 })
            }
        } finally {
            server.close()
            DataStore.connectionTestConcurrent = savedConcurrency
        }
    }

    @Test
    fun aScreenAskedForAgainAfterItsSettingChangedIsBuiltAnew() = launch { scenario ->
        val saved = DataStore.alwaysShowAddress
        try {
            val home = onMain(scenario) { it.currentScreen() as ConfigurationFragment }
            assertEquals(saved, home.alwaysShowAddress)
            runBlocking { ApiSettings(context) { BaseService.State.Idle }.patch(JSONObject().put(Key.ALWAYS_SHOW_ADDRESS, !saved), false) }
            runBlocking { ApiUi.navigate("profiles") }
            settle()
            val shown = onMain(scenario) { it.currentScreen() as ConfigurationFragment }
            assertNotSame("Home was kept with the old setting", home, shown)
            assertEquals("Home shows the new setting", !saved, shown.alwaysShowAddress)
            // Asked for again with nothing changed, the screen stays.
            runBlocking { ApiUi.navigate("profiles") }
            settle()
            assertSame(shown, onMain(scenario) { it.currentScreen() })
        } finally {
            DataStore.alwaysShowAddress = saved
        }
    }

    @Test
    fun homeOffScreenTakesItsPageCallbackOnceAfterReloads() {
        val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Shell test favorites $run", userOrder = 1_000_000L)).also(groups::add)
        val profile = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group, userOrder = 1L).putBean(SOCKSBean().applyDefaultValues().apply { name = "Shell test favorite $run" }),
        )
        DataStore.selectedGroup = group
        val savedFavorites = DataStore.favoriteProfiles
        try {
            // No other pin: the Favorites tab comes and goes with this one.
            DataStore.favoriteProfiles = emptyList()
            launch { scenario ->
                val home = onMain(scenario) { it.currentScreen() as ConfigurationFragment }
                scenario.onActivity { it.show(Destination.Proxies) }
                settle()
                // Two favorite changes, a while apart, each reloading Home's tabs while Home is out of the window: each
                // reaches Home's tabs.
                for (added in listOf(true, false)) {
                    DataStore.updateFavoriteProfiles { if (added) it + profile else it - profile }
                    runBlocking { GroupManager.postReload(FAVORITES_GROUP_ID) }
                    settle()
                    assertEquals("Home's tabs after the pin ${if (added) "came" else "went"}", added, context.getString(R.string.favorites) in onMain(scenario) { home.tabNames })
                }
                scenario.onActivity { it.show(Home) }
                settle()
                assertSame(home, onMain(scenario) { it.currentScreen() })
                // The last reload, made off screen, is the one on show: no Favorites tab once its pin went.
                assertFalse("Home's tabs", context.getString(R.string.favorites) in onMain(scenario) { home.tabNames })
            }
        } finally {
            DataStore.favoriteProfiles = savedFavorites
        }
    }

    @Test
    fun aWindowRecreatedInTheMiddleOfASwitchBringsBackOnlyTheStacksScreens() {
        val savedRead = LogcatFragment.read
        var reads = 0
        LogcatFragment.read = {
            reads++
            savedRead(it)
        }
        try {
            launch { scenario ->
                scenario.onActivity { it.show(Logs) }
                settle()
                await("the log's read") { reads > 0 }
                val before = reads
                // About replaces Logs, and the window goes before the switch has run its course.
                scenario.onActivity {
                    it.show(Destination.About)
                    it.recreate()
                }
                settle()
                assertEquals(listOf(Home, Destination.About), stack(scenario))
                assertTrue(onMain(scenario) { it.currentScreen() is AboutFragment })
                assertEquals("Logs came back off the stack", null, onMain(scenario) { it.supportFragmentManager.findFragmentByTag(Logs.toString()) })
                assertEquals("Logs read the log again", before, reads)
            }
        } finally {
            LogcatFragment.read = savedRead
        }
    }

    @Test
    fun aKeptScreenOffTheTopStaysPausedThroughARecreationInTheMiddleOfASwitch() = launch { scenario ->
        scenario.onActivity { it.show(Groups) }
        settle()
        // About replaces Groups, which keeps alive, and the window goes before the switch has paused Groups.
        scenario.onActivity {
            it.show(Destination.About)
            it.recreate()
        }
        settle()
        assertTrue(onMain(scenario) { it.currentScreen() is AboutFragment })
        // At most started while off screen (a restored screen waits, created, until its container comes back).
        val groups = onMain(scenario) { it.supportFragmentManager.findFragmentByTag(Groups.toString())?.lifecycle?.currentState }
        assertFalse("Groups off screen is $groups", groups!!.isAtLeast(Lifecycle.State.RESUMED))
        assertFalse("Home off screen is ${homeState(scenario)}", homeState(scenario)!!.isAtLeast(Lifecycle.State.RESUMED))
        // Shown again, it resumes.
        scenario.onActivity { it.show(Groups) }
        settle()
        assertEquals(Lifecycle.State.RESUMED, onMain(scenario) { it.currentScreen()?.lifecycle?.currentState })
        assertTrue(onMain(scenario) { it.currentScreen() is GroupFragment })
    }

    @Test
    fun aHiddenConnectButtonIsOutOfTheKeysReach() {
        val saved = DataStore.showBottomBar
        DataStore.showBottomBar = false
        try {
            launch { scenario ->
                scenario.onActivity { it.show(Settings) }
                settle()
                assertFalse(onMain(scenario) { it.bottomRoom.orbShown })
                // Home's list, going, settles its scroll and asks for the button late: not over Settings.
                scenario.onActivity { it.showFab() }
                settle()
                assertFalse("a late scroll showed the button over Settings", onMain(scenario) { it.bottomRoom.orbShown })
                // It keeps its place, with no action and no focus.
                compose.onNodeWithTag(ORB, useUnmergedTree = true).assertExists()
                assertTrue("the hidden button takes a click", compose.onAllNodes(hasTestTag(ORB) and hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
                // Not connected, the stats bar offers no connection check either.
                assertTrue("the stats bar takes a click", compose.onAllNodes(hasTestTag(STATS) and hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
                instrumentation.setInTouchMode(false)
                repeat(40) {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
                    compose.waitForIdle()
                    assertTrue("Tab reached the hidden connect button", compose.onAllNodes(hasTestTag(ORB) and isFocused(), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
                }
            }
        } finally {
            DataStore.showBottomBar = saved
        }
    }

    /**
     * A palette change with Home showing, as Settings and the local API make it (the window recreated): Home's toolbar
     * comes back whole, below the status bar, with its title and buttons, and its tabs below it.
     */
    @Test
    fun homesToolbarComesBackWholeAfterAPaletteChange() {
        val saved = listOf(DataStore.appTheme, DataStore.nightTheme)
        val savedGlass = DataStore.liquidGlass
        try {
            for ((theme, night, glass) in listOf(Triple(Theme.PINK, 2, true), Triple(Theme.DARK_HIGH_CONTRAST, 1, false))) {
                launch { scenario ->
                    DataStore.appTheme = theme
                    DataStore.nightTheme = night
                    DataStore.liquidGlass = glass
                    runBlocking { ApiUi.recreate() }
                    settle()
                    SystemClock.sleep(2000)
                    val name = "theme $theme, glass $glass"
                    var statusBar = 0f
                    scenario.onActivity { activity ->
                        statusBar = ViewCompat.getRootWindowInsets(activity.window.decorView)!!.getInsets(WindowInsetsCompat.Type.statusBars()).top.toFloat()
                    }
                    // The bar's title and drawer button show whole, below the status bar; the tabs below them.
                    val title = compose.onShownNode(hasText(context.getString(R.string.menu_home))).fetchSemanticsNode().boundsInWindow
                    assertTrue("$name: the title at ${title.top} is under the status bar ending at $statusBar", title.top >= statusBar && title.height > 0f)
                    val button = compose.onShownNode(hasContentDescription(context.getString(R.string.open_menu))).fetchSemanticsNode().boundsInWindow
                    assertTrue("$name: the drawer button shows", button.top >= statusBar && button.width > 0f)
                    val tabs = compose.onAllNodes(hasTestTag(HOME_TABS)).fetchSemanticsNodes().firstOrNull()?.boundsInWindow
                    if (tabs != null) assertTrue("$name: the tabs at ${tabs.top} are under the bar ending at ${button.bottom}", tabs.top >= button.bottom - 1f)
                }
            }
        } finally {
            DataStore.appTheme = saved[0]
            DataStore.nightTheme = saved[1]
            DataStore.liquidGlass = savedGlass
            runBlocking {
                withContext(Dispatchers.Main) {
                    Theme.currentNightMode = DataStore.nightTheme
                    Theme.apply(NekoBox.application)
                    Theme.applyNightTheme()
                }
            }
        }
    }

    @Test
    fun aGroupAddedWhileHomeIsOffScreenGetsOneTab() {
        val name = "Shell test added $run"
        launch { scenario ->
            val home = onMain(scenario) { it.currentScreen() as ConfigurationFragment }
            scenario.onActivity { it.show(Groups) }
            settle()
            // As a subscription imported from Groups: the group is added, then its update reloads the screens.
            val group = runBlocking { GroupManager.createGroup(ProxyGroup(name = name)) }.id.also(groups::add)
            runBlocking { GroupManager.postReload(group) }
            settle()
            scenario.onActivity { it.show(Home) }
            settle()
            assertSame(home, onMain(scenario) { it.currentScreen() })
            val names = onMain(scenario) { home.tabNames }
            assertEquals("Home's tabs of $name", 1, names.count { it == name })
            assertEquals("Home's tabs", 1, compose.onAllNodes(hasTestTag(HOME_TAB) and hasText(name)).fetchSemanticsNodes().size)
        }
    }

    @Test
    fun backOnHomeStartedFromTheAppIconIsThePlatformsWithItsPreview() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        // The app's icon: its enabled launcher entry, started (as far as the app can tell) by the home screen.
        val home = context.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)!!.activityInfo.packageName
        val icon = context.packageManager.getLaunchIntentForPackage(context.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://$home"))
        context.startActivity(icon)
        var shell: MainActivity? = null
        await("the window") {
            shell = onMainThread { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().firstOrNull() }
            shell != null
        }
        val activity = shell!!
        settle()
        assertTrue(onMainThread { activity.isTaskRoot })
        // No callback of the app's takes it: the system previews the way to the launcher and puts the task back.
        assertTrue(onMainThread { activity.leavesByPlatform })
        assertFalse("the app takes Home's Back", onMainThread { activity.onBackPressedDispatcher.hasEnabledCallbacks() })
        // From Android 14 the platform checks that the home screen itself started the task, which a test cannot do: it
        // would end this window.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            onMainThread { activity.finish() }
            return
        }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("the task in the back") { onMainThread { activity.lifecycle.currentState == Lifecycle.State.CREATED } }
        assertFalse("the window ended", onMainThread { activity.isFinishing || activity.isDestroyed })
        onMainThread { activity.finish() }
    }

    @Test
    fun backOnHomeStartedOtherwiseLeavesByTheShellNotEndingTheWindow() {
        // Started as a launcher would start it, but not from a launcher entry: the platform would end the window.
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClass(context, MainActivity::class.java)
        launch(launcher) { scenario ->
            assertFalse(onMain(scenario) { it.leavesByPlatform })
            back(scenario)
            await("the task leaves") { scenario.state == Lifecycle.State.CREATED }
        }
    }

    private fun <T> onMainThread(read: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = read() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    @Test
    fun dpadLeftAtHomesLeftEdgeMovesTheFocusIntoTheDrawer() {
        launch { scenario ->
            instrumentation.setInTouchMode(false)
            settle()
            // As Home opened it: a group an earlier run left selected and removed since gives way to the first one.
            val selectedScreen = DataStore.selectedGroup
            // The leftmost control of the first screen, its drawer button: nothing lies to its left.
            compose.onShownNode(hasContentDescription(context.getString(R.string.open_menu))).requestFocus()
            settle()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            settle()
            assertTrue("the drawer opens", onMain(scenario) { it.drawerOpen })
            assertTrue("the focus is in the drawer", compose.onAllNodes(isFocused() and hasAnyAncestor(hasTestTag(DRAWER))).fetchSemanticsNodes().isNotEmpty())
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            settle()
            assertNotEquals("a drawer item opens its screen", listOf(Home), stack(scenario))
            assertFalse(onMain(scenario) { it.drawerOpen })
            assertEquals(selectedScreen, DataStore.selectedGroup)
        }
    }

    private fun launch(intent: Intent = Intent(context, MainActivity::class.java), block: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch<MainActivity>(intent).use { scenario ->
        settle()
        block(scenario)
    }

    // A back gesture from the left edge, under way.
    private fun gesture(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity {
            it.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(10f, 800f, 0f, BackEventCompat.EDGE_LEFT))
            it.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(200f, 800f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        settle()
    }

    // The hub's screen in the window, drawn. Not through the Compose rule: a preview is not resumed, and the rule reads
    // resumed screens only.
    private fun hubComposed() = InstrumentationRegistry.getInstrumentation().let { instrumentation ->
        var shown = false
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().firstOrNull()
            val hub = activity?.supportFragmentManager?.findFragmentByTag(Diagnostics.toString())?.view as? ViewGroup
            shown = hub != null && hub.isAttachedToWindow && hub.width > 0 && hub.childCount > 0
        }
        shown
    }

    private fun homeState(scenario: ActivityScenario<MainActivity>) = onMain(scenario) { it.supportFragmentManager.findFragmentByTag(Home.toString())?.lifecycle?.currentState }

    private fun openSettingsSearch() {
        compose.onNodeWithContentDescription(context.getString(R.string.settings_search_hint)).performClick()
        settle()
        assertTrue(searchOpen())
    }

    private fun searchOpen() = compose.onAllNodes(hasTestTag(SETTINGS_SEARCH)).fetchSemanticsNodes().isNotEmpty()

    private fun settingsRowMatcher(title: String) = hasText(title) and hasClickAction() and hasAnyAncestor(hasTestTag(SETTINGS_LIST))

    private fun settingsRow(title: Int) = compose.onNode(settingsRowMatcher(context.getString(title)))

    private fun stack(scenario: ActivityScenario<MainActivity>) = onMain(scenario) { it.backStack.toList() }

    private fun back(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
    }

    private fun dialogShows(text: String) = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)?.isNotEmpty() == true

    private fun awaitDialog(text: String) = await("the question naming $text") { dialogShows(text) }

    private fun dialogButton(id: String) {
        instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId(id).single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
        settle()
    }

    private fun <T> onMain(scenario: ActivityScenario<MainActivity>, read: (MainActivity) -> T): T {
        var value: Result<T>? = null
        scenario.onActivity { value = runCatching { read(it) } }
        return value!!.getOrThrow()
    }

    private fun await(what: String, timeout: Long = 20_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }

    private fun settle() {
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(800)
    }

    // With the animations slowed twentyfold, a switch takes 4.4 s.
    private fun settleSlowed() {
        settle()
        SystemClock.sleep(5_000)
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    // The screen's top fifth below the status bar: its bar and first rows, clear of the connect button.
    private fun screenTop(): IntArray = instrumentation.uiAutomation.takeScreenshot()!!.copy(Bitmap.Config.ARGB_8888, false).let { shot ->
        val rows = shot.height / 5
        IntArray(shot.width * rows).also { shot.getPixels(it, 0, shot.width, 0, shot.height / 10, shot.width, rows) }
    }

    private fun assertSameTop(what: String, expected: IntArray) {
        val now = screenTop()
        val differing = now.indices.count { now[it] != expected[it] }
        assertTrue("$what: $differing of ${now.size} pixels differ", differing < now.size / 50)
    }
}
