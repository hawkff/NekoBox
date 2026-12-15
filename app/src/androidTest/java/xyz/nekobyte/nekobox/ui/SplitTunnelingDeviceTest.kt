package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.api.ApiSettings
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ui.compose.APP_BAR
import xyz.nekobyte.nekobox.ui.compose.APP_LIST
import xyz.nekobyte.nekobox.ui.compose.APP_ROW
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
import xyz.nekobyte.nekobox.utils.PackageCache
import xyz.nekobyte.nekobox.utils.Theme
import java.io.File
import java.util.UUID

/**
 * The Split tunneling screen and the app picker on a device: ui.navigate apps, search, Show system apps, Invert on an
 * empty list (all) and Clear (none), a long list scrolled to its end, and the stored values; with the VPN running, a
 * change reloads it only after Apply, the VPN then covers the apps as chosen, and Home offers Apply once: not again for a
 * change applied on the screen, but for a change the local API made while Home was away.
 */
@RunWith(AndroidJUnit4::class)
class SplitTunnelingDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val shots = File(context.getExternalFilesDir(null), "split-shots").apply { mkdirs() }

    // Names of this test's fixtures, one per run.
    private val run = UUID.randomUUID().toString().substring(0, 8)

    /** The settings the tests change, as they were. */
    private class Saved(val on: Boolean, val bypass: Boolean, val apps: String, val draft: String, val mode: String, val profile: Long, val asking: Boolean)

    private lateinit var saved: Saved

    @Before
    fun setUp() {
        saved = Saved(DataStore.proxyApps, DataStore.bypass, DataStore.individual, DataStore.routePackages, DataStore.serviceMode, DataStore.selectedProxy, DataStore.askForBackgroundUse)
        ServiceReload.reset()
    }

    @After
    fun tearDown() {
        DataStore.proxyApps = saved.on
        DataStore.bypass = saved.bypass
        DataStore.individual = saved.apps
        DataStore.routePackages = saved.draft
        DataStore.serviceMode = saved.mode
        DataStore.selectedProxy = saved.profile
        DataStore.askForBackgroundUse = saved.asking
        runBlocking(Dispatchers.IO) { DataStore.configurationStore.awaitWrites() }
        ServiceReload.reset()
    }

    private val rows = hasTestTag(APP_ROW)

    private fun row(app: ApplicationInfo) = hasText("${app.packageName} (${app.uid})") and rows

    private val search = hasSetTextAction() and hasAnyAncestor(hasTestTag(APP_LIST))

    private val chosen = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On)

    private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    // The screen's own ⋮, in its top bar: the screens behind it may have one too.
    private fun menu(item: Int) {
        compose.onNode(hasContentDescription(context.getString(R.string.more_options)) and hasAnyAncestor(hasTestTag(GLASS_BAR) or hasTestTag(APP_BAR))).performClick()
        compose.onNodeWithText(context.getString(item)).performClick()
        compose.waitForIdle()
    }

    private fun lines(text: String?) = text.orEmpty().lines().filter { it.isNotEmpty() }.toSet()

    // The installed apps that use the network, as the lists show them (this app left out), with their names.
    private fun listed(): List<Pair<ApplicationInfo, String>> {
        PackageCache.reload()
        return PackageCache.installedPackages.values.mapNotNull { it.applicationInfo }.filter { it.packageName != BuildConfig.APPLICATION_ID }
            .map { it to it.loadLabel(context.packageManager).toString() }
    }

    private fun isSystem(app: ApplicationInfo) = app.flags and ApplicationInfo.FLAG_SYSTEM != 0

    @Test
    fun uiNavigateAppsOpensSplitTunnelingAndChangesNothing() {
        DataStore.proxyApps = false
        DataStore.individual = "com.example.absent"
        ActivityScenario.launch(MainActivity::class.java).use {
            settle()
            runBlocking { ApiUi.navigate("apps") }
            await("the Split tunneling screen") { resumed() is SplitTunnelingActivity }
            awaitNode(search)
            compose.onNode(hasText(context.getString(R.string.split_tunneling)) and hasAnyAncestor(hasTestTag(GLASS_BAR) or hasTestTag(APP_BAR))).assertExists()
            assertFalse(DataStore.proxyApps)
            assertEquals("com.example.absent", DataStore.individual)
            shoot("screen.png")
            finish(resumed()!!)
        }
    }

    // Search, Show system apps, Invert from nothing (every app) and Clear (none), and the list scrolled to its last app.
    @Test
    fun theListSearchesShowsSystemAppsInvertsClearsAndScrolls() {
        DataStore.individual = ""
        val apps = listed()
        val system = apps.map { it.first }.filter(::isSystem).minBy { it.packageName }
        ActivityScenario.launch(SplitTunnelingActivity::class.java).use {
            awaitNode(search)
            // System apps start hidden. The switch changes only the list, never the selection.
            compose.onNode(search).performTextReplacement(system.packageName)
            awaitNode(hasText(context.getString(R.string.app_list_system_hidden), substring = true))
            shoot("search-system-hidden.png")
            // The keyboard can leave only the first result visible. Several packages can match "android".
            val list = compose.onNode(hasTestTag(APP_LIST))
            val filter = hasText(context.getString(R.string.show_system_apps))
            list.performScrollToNode(filter)
            compose.onNode(filter).performClick()
            list.performScrollToNode(row(system))
            compose.onNode(row(system)).assertIsDisplayed().performClick()
            val saved = DataStore.individual
            assertTrue(system.packageName in lines(saved))
            list.performScrollToNode(filter)
            compose.onNode(filter).performClick()
            compose.onNode(row(system)).assertDoesNotExist()
            assertEquals(saved, DataStore.individual)
            compose.onNode(filter).performClick()
            list.performScrollToNode(row(system))
            compose.onNode(row(system)).assert(chosen).performClick()
            list.performScrollToNode(search)
            compose.onNode(search).performTextReplacement("")

            menu(R.string.invert_selections)
            assertEquals(apps.map { it.first.packageName }.toSet(), lines(DataStore.individual))
            menu(R.string.clear_selections)
            assertEquals("", DataStore.individual)
            assertTrue(compose.onAllNodes(rows and chosen).fetchSemanticsNodes().isEmpty())

            // A long list, where the device has one: its last app by name is reached, and flings back up show the search
            // again.
            if (apps.size >= 30) {
                val last = apps.maxWith(compareBy { it.second }).first
                compose.onNode(hasTestTag(APP_LIST)).performScrollToNode(row(last))
                compose.onNode(row(last)).assertIsDisplayed()
                shoot("list-end.png")
                repeat(3) { compose.onNode(hasTestTag(APP_LIST)).performTouchInput { swipeUp() } }
                compose.onNode(hasTestTag(APP_LIST)).performScrollToNode(search)
                compose.onNode(search).assertIsDisplayed()
            }
        }
    }

    // The picker of a rule or Tailcat profile: the same list, its answer in the result.
    @Test
    fun thePickerAnswersWithThePickedApps() {
        val apps = listed().map { it.first }
        ActivityScenario.launchActivityForResult<AppPickerActivity>(AppPickerActivity.intent(context, "")).use { scenario ->
            // The pickers hide system apps at first; an emulator may have no other app that uses the network.
            awaitNode(search)
            compose.onNodeWithText(context.getString(R.string.show_system_apps)).performClick()
            awaitNode(rows)
            menu(R.string.invert_selections)
            menu(R.string.clear_selections)
            val app = apps.first()
            compose.onNode(search).performTextReplacement(app.packageName)
            awaitNode(row(app))
            compose.onNode(row(app)).performClick()
            compose.onNode(row(app)).assert(chosen)
            scenario.onActivity { it.finish() }
            val result = scenario.result
            assertEquals(Activity.RESULT_OK, result.resultCode)
            assertTrue(app.packageName in lines(result.resultData.getStringExtra(AppPickerActivity.EXTRA_PACKAGES)))
        }
    }

    /** A VPN profile and two other apps with UIDs of their own, one to choose and one left out; the VPN stopped after. */
    private fun withVpnProfile(block: (picked: ApplicationInfo, other: ApplicationInfo) -> Unit) {
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= 33) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        val ownUid = context.applicationInfo.uid
        val apps = listed().map { it.first }.filter { it.uid != ownUid && it.uid >= 10_000 }.groupBy { it.uid }.filterValues { it.size == 1 }.values.map { it.single() }
        val group = runBlocking(Dispatchers.IO) {
            // A fresh install makes its default routing rules on first read, and Home offers Apply for them while the VPN
            // runs: made now, before the VPN, so the offers on Home are the test's own.
            ProfileManager.getRules()
            GroupManager.createGroup(ProxyGroup(name = "Split tunneling check")).also { group ->
                // Nothing listens on the port; the VPN connects without using the server.
                DataStore.selectedProxy = ProfileManager.createProfile(
                    group.id,
                    SOCKSBean().apply {
                        name = "Split tunneling check"
                        serverAddress = "127.0.0.1"
                        serverPort = 9
                    },
                ).id
                DataStore.serviceMode = Key.MODE_VPN
                DataStore.askForBackgroundUse = false
                DataStore.proxyApps = false
                DataStore.bypass = false
                DataStore.individual = ""
                DataStore.configurationStore.awaitWrites()
            }
        }
        try {
            block(apps[0], apps[1])
        } finally {
            NekoBox.stopService()
            runCatching { await("the VPN to stop", 30_000) { !DataStore.serviceState.started && covers(0) == null } }
            runBlocking(Dispatchers.IO) { GroupManager.deleteGroup(group.id) }
            shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }

    // Split tunneling's search, the app's row and the switch on.
    private fun chooseAndTurnOn(picked: ApplicationInfo) {
        awaitNode(search)
        if (isSystem(picked)) compose.onNodeWithText(context.getString(R.string.show_system_apps)).performClick()
        compose.onNode(search).performTextReplacement(picked.packageName)
        awaitNode(row(picked))
        compose.onNode(row(picked)).performClick()
        compose.onNode(switch).performClick()
        assertTrue(DataStore.proxyApps)
        assertEquals(picked.packageName, DataStore.individual)
    }

    @Test
    fun blockingAnExcludedAppBringsItIntoTheVpnUntilUnblocked() = withVpnProfile { picked, _ ->
        val original = DataStore.blockedApps
        val lan = DataStore.bypassLan
        val global = DataStore.globalMode
        try {
            DataStore.blockedApps = ""
            DataStore.proxyApps = true
            DataStore.bypass = true
            DataStore.individual = picked.packageName
            DataStore.bypassLan = true
            DataStore.globalMode = true
            runBlocking { DataStore.configurationStore.awaitWrites() }
            ActivityScenario.launch(MainActivity::class.java).use { home ->
                await("the service's state") { DataStore.serviceState != BaseService.State.Idle }
                NekoBox.startService()
                await("initial split tunnel", 60_000) { DataStore.serviceState == BaseService.State.Connected && covers(picked.uid) == false }
                home.onActivity { it.show(Destination.Settings) }
                val page = hasText(context.getString(R.string.blocked_apps)) and hasClickAction()
                awaitNode(page)
                compose.onNode(page).performClick()
                awaitNode(search)
                if (isSystem(picked)) compose.onNodeWithText(context.getString(R.string.show_system_apps)).performClick()
                compose.onNode(search).performTextReplacement(picked.packageName)
                awaitNode(row(picked))
                compose.onNode(row(picked)).performClick()
                awaitNode(homeApply)
                assertEquals(picked.packageName, DataStore.blockedApps)
                assertEquals(false, covers(picked.uid))
                compose.onNode(homeApply).performClick()
                await("block takes priority", 60_000) { covers(picked.uid) == true && DataStore.serviceState == BaseService.State.Connected }
                compose.onNode(row(picked)).assert(chosen).performClick()
                awaitNode(homeApply)
                compose.onNode(homeApply).performClick()
                await("split tunnel restored", 60_000) { covers(picked.uid) == false && DataStore.serviceState == BaseService.State.Connected }
                assertEquals(picked.packageName, DataStore.individual)
            }
        } finally {
            DataStore.blockedApps = original
            DataStore.bypassLan = lan
            DataStore.globalMode = global
        }
    }

    @Test
    fun applyReloadsTheVpnOnlyWhenTappedAndHomeOffersItOnce() = withVpnProfile { picked, other ->
        ActivityScenario.launch(MainActivity::class.java).use { home ->
            await("the service's state") { DataStore.serviceState != BaseService.State.Idle }
            NekoBox.startService()
            await("the VPN for every app", 60_000) { DataStore.serviceState == BaseService.State.Connected && covers(other.uid) == true }

            runBlocking { ApiUi.navigate("apps") }
            await("the Split tunneling screen") { resumed() is SplitTunnelingActivity }
            chooseAndTurnOn(picked)

            // On: nothing reloads before Apply; a message meanwhile (a paste) leaves Apply in view, keyboard up or not.
            awaitNode(splitApply)
            menu(R.string.action_export_clipboard)
            menu(R.string.action_import)
            compose.onNode(splitApply).assertIsDisplayed()
            shoot("apply.png")
            SystemClock.sleep(3_000)
            assertEquals(true, covers(other.uid))
            // Rotated (recreated) before Apply: the new screen offers it too.
            val split = resumed()!!
            onMain { split.recreate() }
            await("the recreated screen") { resumed().let { it is SplitTunnelingActivity && it !== split } }
            awaitNode(splitApply)
            compose.onNode(splitApply).assertIsDisplayed().performClick()
            await("the VPN for the chosen app only", 60_000) { covers(other.uid) == false && covers(picked.uid) == true }
            assertFalse(ServiceReload.pending.value)
            compose.waitUntil(10_000) { compose.onAllNodes(splitApply).fetchSemanticsNodes().isEmpty() }

            // Off: the same.
            compose.onNode(switch).performClick()
            assertFalse(DataStore.proxyApps)
            awaitNode(splitApply)
            SystemClock.sleep(3_000)
            assertEquals(false, covers(other.uid))
            compose.onNode(splitApply).assertIsDisplayed().performClick()
            await("the VPN for every app again", 60_000) { covers(other.uid) == true }
            assertFalse(ServiceReload.pending.value)

            // Back home: applied on the screen, so Home does not offer it again.
            finish(resumed()!!)
            await("Home") { resumed() is MainActivity }
            settle()
            assertTrue("Home offers Apply, pending ${ServiceReload.pending.value}, ${stages()}", compose.onAllNodes(homeApply).fetchSemanticsNodes().isEmpty())

            // A change the local API makes while Home is away is offered on Split, and on Home when it shows again.
            runBlocking { ApiUi.navigate("apps") }
            await("the Split tunneling screen") { resumed() is SplitTunnelingActivity }
            runBlocking(Dispatchers.IO) { ApiSettings(context) { DataStore.serviceState }.patch(JSONObject().put(Key.PROXY_APPS, true), confirm = true) }
            assertTrue(ServiceReload.pending.value)
            awaitNode(splitApply)
            finish(resumed()!!)
            await("Home") { resumed() is MainActivity }
            awaitNode(homeApply)
            compose.onNode(homeApply).assertIsDisplayed()
            shoot("home-apply.png")
            // A message stacks above the bar, which stays.
            val shown = resumed() as MainActivity
            onMain { shown.snackbar("Split tunneling test message").show() }
            awaitMessageAboveTheBar(shown, "Split tunneling test message")
            // Recreated, Home hears the service again and offers it again.
            home.recreate()
            awaitNode(homeApply)
            SystemClock.sleep(3_000)
            assertEquals(true, covers(other.uid))
            compose.onNode(homeApply).assertIsDisplayed().performClick()
            await("the VPN for the chosen app only", 60_000) { covers(other.uid) == false && covers(picked.uid) == true }
        }
    }

    // With a split tunneling change pending, the drawer's screens keep Apply in a bar: two rule removals in a row, then
    // the second Undo brings both rules back; a message from the Backup screen shows above the bar, which stays.
    @Test
    fun messagesOnTheDrawersScreensStackAboveTheApplyBar() = withVpnProfile { _, other ->
        val names = listOf("Split tunneling test rule one $run", "Split tunneling test rule two $run")
        val server = DataStore.webdavServer
        val ids = createRules(names)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { home ->
                await("the service's state") { DataStore.serviceState != BaseService.State.Idle }
                NekoBox.startService()
                await("the VPN for every app", 60_000) { DataStore.serviceState == BaseService.State.Connected && covers(other.uid) == true }
                DataStore.proxyApps = true
                awaitNode(homeApply)
                shoot("home-bar.png")

                home.onActivity { it.showRouting(options = false) }
                settle()
                val screen = resumed() as MainActivity
                swipeAway(names[0])
                awaitMessageAboveTheBar(screen, context.resources.getQuantityString(R.plurals.removed, 1, 1))
                swipeAway(names[1])
                val undo = checkNotNull(awaitMessageAboveTheBar(screen, context.resources.getQuantityString(R.plurals.removed, 2, 2))) { "no Undo" }
                shoot("home-undo.png")
                onMain { undo.performClick() }
                // Past the time the removals would have been written.
                SystemClock.sleep(4_000)
                val kept = runBlocking(Dispatchers.IO) { ProfileDatabase.rulesDao.allRules().map { it.name } }
                assertTrue("both rules kept: $kept", names.all { it in kept })

                DataStore.webdavServer = ""
                home.onActivity { it.show(Destination.Backup) }
                val upload = hasText(context.getString(R.string.backup_to_webdav)) and hasClickAction()
                awaitNode(upload)
                compose.onNode(upload).performScrollTo().performClick()
                awaitMessageAboveTheBar(screen, context.getString(R.string.webdav_server_empty))

                compose.onNode(homeApply).performClick()
                await("applied") { !ServiceReload.pending.value }
                compose.waitUntil(10_000) { compose.onAllNodes(homeApply).fetchSemanticsNodes().isEmpty() }
            }
        } finally {
            DataStore.webdavServer = server
            deleteRules(ids)
        }
    }

    // Rules named for this run only, so the screen's finders and the cleanup never meet a rule that was there before.
    private fun createRules(names: List<String>) = runBlocking(Dispatchers.IO) {
        names.map { ProfileManager.createRule(RuleEntity(name = it, enabled = true, domains = "domain:example.test", outbound = -1)).id }
    }

    private fun deleteRules(ids: List<Long>) = runBlocking(Dispatchers.IO) { ids.forEach { ProfileManager.deleteRule(it) } }

    // A rule switched while another rule's Undo waits offers Apply in the bar only: the Undo stays, above the bar, and
    // brings the swiped rule back.
    @Test
    fun switchingARuleKeepsTheUndoOfAnother() = withVpnProfile { _, other ->
        val names = listOf("Split tunneling test swiped rule $run", "Split tunneling test switched rule $run")
        val ids = createRules(names)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { home ->
                await("the service's state") { DataStore.serviceState != BaseService.State.Idle }
                NekoBox.startService()
                await("the VPN for every app", 60_000) { DataStore.serviceState == BaseService.State.Connected && covers(other.uid) == true }
                home.onActivity { it.showRouting(options = false) }
                settle()
                val screen = resumed() as MainActivity
                assertTrue("Apply offered before any change", compose.onAllNodes(homeApply).fetchSemanticsNodes().isEmpty())
                val removed = context.resources.getQuantityString(R.plurals.removed, 1, 1)
                swipeAway(names[0])
                await("the Undo") { snackbar(screen)?.text?.toString() == removed }
                compose.onNode(hasContentDescription(names[1], substring = true) and isToggleable() and hasAnyAncestor(hasTestTag(ROUTE_RULE))).performClick()
                awaitNode(homeApply)
                await("the switch written") { runBlocking(Dispatchers.IO) { ProfileDatabase.rulesDao.allRules().single { it.name == names[1] }.enabled } == false }
                val undo = checkNotNull(awaitMessageAboveTheBar(screen, removed)) { "no Undo" }
                onMain { undo.performClick() }
                awaitNode(hasTestTag(ROUTE_RULE) and hasContentDescription(names[0], substring = true))
                // Past the time the removal would have been written.
                SystemClock.sleep(4_000)
                val kept = runBlocking(Dispatchers.IO) { ProfileDatabase.rulesDao.allRules().map { it.name } }
                assertTrue("the swiped rule kept: $kept", names[0] in kept)

                compose.onNode(homeApply).performClick()
                await("applied") { !ServiceReload.pending.value }
            }
        } finally {
            deleteRules(ids)
        }
    }

    // Lists made while Apply already shows end above it: a group's page built only when it opens (beyond the pages built
    // ahead), with the connect button and the stats bar shown, and Routing opened in a Home made anew while Apply shows.
    @Test
    fun listsMadeWhileTheApplyBarShowsEndAboveIt() = withVpnProfile { _, other ->
        val groups = runBlocking(Dispatchers.IO) {
            (1..5).map { n ->
                GroupManager.createGroup(ProxyGroup(name = "Split tunneling list $n $run")).also { group ->
                    repeat(25) { i ->
                        ProfileManager.createProfile(
                            group.id,
                            SOCKSBean().apply {
                                name = "List $n profile $i"
                                serverAddress = "127.0.0.1"
                                serverPort = 9
                            },
                        )
                    }
                }
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { home ->
                await("the service's state") { DataStore.serviceState != BaseService.State.Idle }
                NekoBox.startService()
                await("the VPN for every app", 60_000) { DataStore.serviceState == BaseService.State.Connected && covers(other.uid) == true }
                DataStore.proxyApps = true
                awaitNode(homeApply)

                // Straight to the page, without the pager's slide, so one page shows when the list is read.
                home.onActivity { assertTrue((it.currentScreen() as ConfigurationFragment).showGroup(groups.last().id)) }
                lastRowEndsAboveTheBar("List 5 profile 24")
                shoot("home-list-end.png")

                home.recreate()
                awaitNode(homeApply)
                home.onActivity { it.showRouting(options = false) }
                // Finding Everything else can leave it behind Apply. Scroll through the Direct note to the end padding.
                awaitNode(hasTestTag(ROUTE_RULE))
                val list = compose.onNodeWithTag(ROUTE_LIST)
                list.performScrollToNode(hasTestTag(ROUTE_FALLBACK))
                list.performTouchInput { swipeUp(startY = center.y) }
                settle()
                val end = compose.onNodeWithTag(ROUTE_FALLBACK).assertIsDisplayed().fetchSemanticsNode().boundsInWindow.bottom
                val note = compose.onNodeWithText(context.getString(R.string.route_direct_note)).assertIsDisplayed().fetchSemanticsNode()
                val noteEnd = note.positionInWindow.y + note.size.height
                val bar = compose.onNode(hasTestTag(HOME_APPLY_BAR)).fetchSemanticsNode().positionInWindow.y
                shoot("routing-list-end.png")
                assertTrue("Routing's last row ends at $end, the bar starts at $bar", end <= bar + 1)
                assertTrue("Routing's note ends at $noteEnd, the bar starts at $bar", noteEnd <= bar + 1)
            }
        } finally {
            runBlocking(Dispatchers.IO) { groups.forEach { GroupManager.deleteGroup(it.id) } }
        }
    }

    /**
     * Scrolls Home's list on screen to its last row, [last]: it ends above Home's Apply bar, with the connect button and
     * the stats bar shown under the bar.
     */
    private fun lastRowEndsAboveTheBar(last: String) {
        val card = hasTestTag(PROFILE_ROW) and hasText(last)
        // Scrolled to its end again until the last row is there: a list may still be filling.
        await("the last row laid out") {
            runCatching { compose.onShownNode(hasTestTag(PROFILE_LIST)).performScrollToNode(card) }.isSuccess
        }
        // A lazy list composes a row as soon as it nears the end in view: on to the end itself, as a finger goes.
        repeat(3) { compose.onShownNode(hasTestTag(PROFILE_LIST)).performTouchInput { swipeUp() } }
        settle()
        val bar = compose.onNode(hasTestTag(HOME_APPLY_BAR)).fetchSemanticsNode().positionInWindow.y
        val end = compose.onNode(card).fetchSemanticsNode().boundsInWindow.bottom
        val main = resumed() as MainActivity
        assertTrue("the connect button shows", onMain { main.binding.orbAnchor.isShown })
        assertTrue("the last row ends at $end, the bar starts at $bar", end <= bar + 1)
    }

    // With the connect button off the drawer's screens and Apply shown, Logs ends just above the bar: no room is kept for
    // the stats bar that is put away there.
    @Test
    fun withTheDockOffLogsEndsJustAboveTheApplyBar() = withVpnProfile { _, other ->
        val dock = DataStore.showBottomBar
        val read = LogcatFragment.read
        DataStore.showBottomBar = false
        LogcatFragment.read = { (1..400).joinToString("\n") { "Split tunneling test log line $it" }.toByteArray() }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { home ->
                await("the service's state") { DataStore.serviceState != BaseService.State.Idle }
                NekoBox.startService()
                await("the VPN for every app", 60_000) { DataStore.serviceState == BaseService.State.Connected && covers(other.uid) == true }
                DataStore.proxyApps = true
                awaitNode(homeApply)
                home.onActivity { it.show(Destination.Logs) }
                awaitNode(hasTestTag(LOG_TEXT))
                repeat(4) { compose.onNode(hasTestTag(LOG_PAGE)).performTouchInput { swipeUp() } }
                settle()
                val text = compose.onNode(hasTestTag(LOG_TEXT)).fetchSemanticsNode()
                val end = text.positionInWindow.y + text.size.height
                val bar = compose.onNode(hasTestTag(HOME_APPLY_BAR)).fetchSemanticsNode().positionInWindow.y
                // The page's own padding around the log.
                val padding = 8 * context.resources.displayMetrics.density
                shoot("logs-end.png")
                assertTrue("the log ends at $end, the bar starts at $bar", end <= bar + 1 && bar - end <= padding + 2)
            }
        } finally {
            DataStore.showBottomBar = dock
            LogcatFragment.read = read
        }
    }

    // Swipes the routing rule [name] away toward the start (left, or right in a right-to-left language) with a real touch,
    // from well inside its row to well inside it: the system's back gesture takes a swipe at the screen's edge.
    private fun swipeAway(name: String) {
        val rule = hasTestTag(ROUTE_RULE) and hasContentDescription(name, substring = true)
        awaitNode(hasTestTag(ROUTE_RULE))
        val list = compose.onNodeWithTag(ROUTE_LIST)
        list.performScrollToNode(rule)
        // Up to a third of the list's height: clear of the messages above the Apply bar, which a swipe would take away.
        // Quickly: an Undo already shown must still be there for the next removal.
        val top = compose.onNode(rule).fetchSemanticsNode().boundsInWindow.top
        val shown = list.fetchSemanticsNode().boundsInWindow
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, top - (shown.top + shown.height / 3)) }
        compose.waitForIdle()
        val row = compose.onNode(rule).fetchSemanticsNode().boundsInWindow
        val y = row.center.y.toInt()
        val rtl = resumed()!!.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val (from, to) = if (rtl) row.right - row.width * 4 / 5 to row.right - row.width / 10 else row.left + row.width * 4 / 5 to row.left + row.width / 10
        shell("input swipe ${from.toInt()} $y ${to.toInt()} $y 300")
        compose.waitUntil(5_000) { compose.onAllNodes(rule).fetchSemanticsNodes().isEmpty() }
    }

    // Home is gone, as with Don't keep activities, and another connection to the service (as the local API keeps) alone
    // hears the VPN start: Split tunneling still offers Apply for its edit.
    @Test
    fun applyIsOfferedWhenAnotherConnectionHearsTheStart() = withVpnProfile { picked, other ->
        ActivityScenario.launch(MainActivity::class.java).use { home ->
            await("the service's state") { DataStore.serviceState != BaseService.State.Idle }
            runBlocking { ApiUi.navigate("apps") }
            await("the Split tunneling screen") { resumed() is SplitTunnelingActivity }
            home.onActivity { it.finish() }
            await("Home gone") { stages()[Stage.DESTROYED].orEmpty().contains(MainActivity::class.java.simpleName) }
            val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_LOCAL_API)
            onMain {
                connection.connect(
                    context,
                    object : NekoBoxConnection.Callback {
                        override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) = Unit
                        override fun onServiceConnected(service: INekoBoxService) = Unit
                    },
                )
            }
            try {
                NekoBox.startService()
                await("the VPN for every app", 60_000) { DataStore.serviceState == BaseService.State.Connected && covers(other.uid) == true }
                chooseAndTurnOn(picked)
                awaitNode(splitApply)
                compose.onNode(splitApply).assertIsDisplayed().performClick()
                await("the VPN for the chosen app only", 60_000) { covers(other.uid) == false && covers(picked.uid) == true }
            } finally {
                onMain { connection.disconnect(context) }
            }
        }
    }

    // The screen in the screenshot palettes, glass off and on.
    @Test
    fun theScreenInEachLook() {
        val savedLook = listOf(DataStore.appTheme, DataStore.nightTheme)
        val savedYou = DataStore.materialYou
        val savedGlass = DataStore.liquidGlass
        fun look(theme: Int, night: Int, materialYou: Boolean, glass: Boolean) {
            DataStore.appTheme = theme
            DataStore.nightTheme = night
            DataStore.materialYou = materialYou
            DataStore.liquidGlass = glass
            Theme.currentNightMode = -1
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(Theme.getNightMode()) }
        }
        DataStore.proxyApps = true
        DataStore.bypass = false
        DataStore.individual = listed().map { it.first.packageName }.sorted().take(3).joinToString("\n")
        try {
            for ((name, theme, night, materialYou) in listOf(
                Look("light", Theme.DYNAMIC, 2, false),
                Look("dark", Theme.DARK_HIGH_CONTRAST, 1, false),
                Look("amoled", Theme.AMOLED, 1, false),
                Look("nord-material-you", Theme.NORD, 1, true),
            )) {
                for (glass in listOf(false, true)) {
                    look(theme, night, materialYou, glass)
                    ActivityScenario.launch(SplitTunnelingActivity::class.java).use {
                        awaitNode(search)
                        shoot("screen-$name-glass-${if (glass) "on" else "off"}.png")
                        if (name == "dark" && !glass) {
                            compose.onNode(hasContentDescription(context.getString(R.string.more_options)) and hasAnyAncestor(hasTestTag(GLASS_BAR) or hasTestTag(APP_BAR))).performClick()
                            shoot("menu.png")
                        }
                    }
                }
            }
        } finally {
            look(savedLook[0], savedLook[1], savedYou, savedGlass)
        }
    }

    private companion object {
        val VPN_TRANSPORT = Regex("""Transports: [A-Z_|]*\bVPN\b""")
    }

    private data class Look(val name: String, val theme: Int, val night: Int, val materialYou: Boolean)

    /**
     * Whether the running VPN takes [uid]'s traffic, from its UID ranges as the system reports them; null with no VPN up,
     * or while Android 10 still reports a VPN just set up without its ranges.
     */
    private fun covers(uid: Int): Boolean? {
        // Its transports read "WIFI|VPN" or the like: the VPN's and its underlying network's.
        val line = shell("dumpsys connectivity").lineSequence().firstOrNull { "NetworkAgentInfo" in it && VPN_TRANSPORT.containsMatchIn(it) } ?: return null
        val ranges = Regex("""Uids: <\{([^}]*)\}>""").find(line)?.groupValues?.get(1) ?: return null
        return ranges.split(',').map { it.trim() }.filter { it.isNotEmpty() }.any { range ->
            val (first, last) = range.split('-').let { ends -> ends[0].toInt() to ends.getOrElse(1) { ends[0] }.toInt() }
            uid in first..last
        }
    }

    private fun snackbar(activity: Activity) = onMain { activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text) }

    // Split tunneling's Apply, in its bar under the top bar.
    private val splitApply get() = hasText(context.getString(R.string.apply)) and hasClickAction() and hasAnyAncestor(hasTestTag(APPLY_BAR))

    private val switch get() = hasContentDescription(context.getString(R.string.split_tunneling)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    // The Apply of the drawer's screens, in its bar at the bottom.
    private val homeApply get() = hasText(context.getString(R.string.apply)) and hasClickAction() and hasAnyAncestor(hasTestTag(HOME_APPLY_BAR))

    /**
     * Waits for [text] in a snackbar of [activity], then checks that it shows in full above Home's Apply bar, which stays
     * in view; returns the snackbar's action button, if it has one, shown and ready for a tap.
     */
    private fun awaitMessageAboveTheBar(activity: Activity, text: String): TextView? {
        await("the message $text") { snackbar(activity)?.text?.toString() == text }
        settle()
        compose.onNode(homeApply).assertIsDisplayed()
        val bar = compose.onNode(hasTestTag(HOME_APPLY_BAR)).fetchSemanticsNode().positionInWindow.y
        return onMain {
            val message = activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
            val shown = Rect()
            assertTrue("$text on screen", message.getGlobalVisibleRect(shown))
            val location = IntArray(2).also { (message.parent as View).getLocationInWindow(it) }
            assertTrue("$text ends at ${location[1] + (message.parent as View).height}, above the bar at $bar", location[1] + (message.parent as View).height <= bar + 1)
            activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_action)?.takeIf { it.isShown && it.isAttachedToWindow }
        }
    }

    private fun finish(activity: Activity) = onMain { activity.finish() }

    // Every activity of the app by its stage, for a failure's message.
    private fun stages() = onMain { Stage.values().associateWith { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it).map { a -> a.javaClass.simpleName } }.filterValues { it.isNotEmpty() } }

    private fun resumed() = onMain { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }

    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return value!!.getOrThrow()
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { String(it.readBytes()) }

    private fun shoot(name: String) {
        compose.waitForIdle()
        settle()
        File(shots, name).outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun settle() {
        // The rule's clock drives Compose: the shell shows a screen once it has caught up.
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_000)
        instrumentation.waitForIdleSync()
    }

    private fun await(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            // The rule's clock drives Compose: what the shell shows comes as it catches up.
            compose.waitForIdle()
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }
}
