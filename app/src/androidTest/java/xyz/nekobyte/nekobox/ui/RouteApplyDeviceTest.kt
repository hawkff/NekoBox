package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.ActivityManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.widget.TextView
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.utils.SendLog
import java.io.File
import java.util.UUID

/**
 * The Apply contract with the VPN running: Global mode changed on the Routing screen and Split tunneling on the Settings
 * hub are saved at once, but the running VPN keeps its config and its apps until Apply; after Apply it runs anew with the
 * change. What the service builds is read from what it logs (cache/neko.log, read through the core): the size of each
 * config, where a rule with many sites makes Global mode's config, which skips the rules, clearly smaller; and the apps
 * each new tunnel leaves out.
 */
@RunWith(AndroidJUnit4::class)
class RouteApplyDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // The group, the profile and the rule of this run, by a name of their own.
    private val name = "Routing apply check ${UUID.randomUUID().toString().substring(0, 8)}"
    private var group = 0L
    private var rule = 0L
    private var savedProxy = 0L
    private var savedMode = ""
    private var savedGlobalMode = false
    private var savedLogLevel = 0
    private var savedAsk = true
    private var savedBottomBar = false
    private var savedProxyApps = false
    private var savedBypass = true
    private var savedIndividual = ""

    // Split tunneling leaves the test package out of the VPN: installed, and not the app itself, which stays in.
    private val leftOut = instrumentation.context.packageName

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        savedProxy = DataStore.selectedProxy
        savedMode = DataStore.serviceMode
        savedGlobalMode = DataStore.globalMode
        savedLogLevel = DataStore.logLevel
        savedAsk = DataStore.askForBackgroundUse
        savedBottomBar = DataStore.showBottomBar
        savedProxyApps = DataStore.proxyApps
        savedBypass = DataStore.bypass
        savedIndividual = DataStore.individual
        runBlocking(Dispatchers.IO) {
            group = GroupManager.createGroup(ProxyGroup(name = name)).id
            // Nothing listens on the port; the VPN connects without using the server.
            val profile = ProfileManager.createProfile(
                group,
                SOCKSBean().apply {
                    name = this@RouteApplyDeviceTest.name
                    serverAddress = "127.0.0.1"
                    serverPort = 9
                },
            )
            rule = ProfileManager.createRule(RuleEntity(name = name, enabled = true, domains = (1..60).joinToString("\n") { "domain:apply-check-$it.example" }, outbound = -2)).id
            DataStore.selectedProxy = profile.id
            DataStore.serviceMode = Key.MODE_VPN
            DataStore.globalMode = false
            DataStore.proxyApps = false
            DataStore.bypass = true
            DataStore.individual = leftOut
            // The service process logs the size of each config it builds once logs are on when it starts.
            DataStore.logLevel = 1
            // A connected app on screen asks for background use, and that dialog would cover the Apply bar.
            DataStore.askForBackgroundUse = false
            DataStore.configurationStore.awaitWrites()
        }
    }

    @After
    fun tearDown() {
        NekoBox.stopService()
        runCatching { await("VPN stopped", 30_000) { !vpnConnected() } }
        runBlocking(Dispatchers.IO) {
            ProfileManager.deleteRule(rule)
            GroupManager.deleteGroup(group)
            DataStore.selectedProxy = savedProxy
            DataStore.serviceMode = savedMode
            DataStore.globalMode = savedGlobalMode
            DataStore.logLevel = savedLogLevel
            DataStore.askForBackgroundUse = savedAsk
            DataStore.showBottomBar = savedBottomBar
            DataStore.proxyApps = savedProxyApps
            DataStore.bypass = savedBypass
            DataStore.individual = savedIndividual
            DataStore.configurationStore.awaitWrites()
        }
        shell("appops set ${context.packageName} ACTIVATE_VPN default")
    }

    // Real window taps, not semantics clicks: the drawn orb must win over the list and the stats bar.
    @Test
    fun theVisibleOrbConnectsAndStopsAcrossItsDiameter() {
        DataStore.showBottomBar = false
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun tap(offset: Float) {
                compose.awaitOrb()
                val position = IntArray(2)
                scenario.onActivity {
                    val orb = requireNotNull(it.bottomRoom.orb)
                    orb.getLocationOnScreen(position)
                    position[0] += (orb.width * (0.5f + offset)).toInt()
                    position[1] += orb.height / 2
                }
                shell("input tap ${position[0]} ${position[1]}")
            }
            await("ready to connect", 20_000) { DataStore.serviceState == BaseService.State.Stopped }
            fun awaitOrbVisibility(expected: Boolean) = await("orb visible = $expected", 10_000) {
                var visible = false
                scenario.onActivity { visible = it.bottomRoom.orbVisible }
                visible == expected
            }

            fun roundTrip() {
                scenario.onActivity { it.show(Destination.Routing) }
                awaitOrbVisibility(false)
                scenario.onActivity { it.pop() }
                awaitOrbVisibility(true)
            }

            roundTrip()
            for (offset in listOf(0f, -0.3f, 0.3f)) {
                tap(offset)
                await("connected at $offset", 30_000) { DataStore.serviceState.connected && vpnConnected() }
                if (offset == 0f) roundTrip()
                tap(offset)
                await("stopped at $offset", 30_000) { DataStore.serviceState == BaseService.State.Stopped && !vpnConnected() }
            }
        }
    }

    @Test
    fun globalModeReachesTheRunningVpnOnlyOnApply() = onRunningVpn(Destination.Routing, ROUTE_TRAFFIC) { scenario ->
        val withRules = configs().last()
        val globalMode = compose.onNode(hasTestTag(ROUTE_TRAFFIC) and hasText(context.getString(R.string.global_mode)) and isToggleable())
        tapAndApply(scenario, globalMode, on = true) { DataStore.globalMode }
        val withoutRules = configs().last()
        assertTrue("Global mode's config $withoutRules is not smaller than $withRules", withoutRules < withRules - 1000)

        tapAndApply(scenario, globalMode, on = false) { DataStore.globalMode }
        val again = configs().last()
        assertTrue("the rules' config $again is not back near $withRules", again > withoutRules + 1000)
    }

    @Test
    fun splitTunnelingReachesTheRunningVpnOnlyOnApply() = onRunningVpn(Destination.Settings, SETTINGS_LIST) { scenario ->
        val start = leftOuts().size
        // Its switch on the Settings hub.
        val split = compose.onNode(hasContentDescription(context.getString(R.string.split_tunneling)) and isToggleable() and hasAnyAncestor(hasTestTag(SETTINGS_LIST)))
        tapAndApply(scenario, split, on = true) { DataStore.proxyApps }
        await("the new tunnel to leave the app out", 30_000) { leftOuts().drop(start).any { it.toInt() > 0 } }

        val before = leftOuts().size
        tapAndApply(scenario, split, on = false) { DataStore.proxyApps }
        // The tunnel built after Apply leaves no app out.
        watch(3_000)
        assertEquals(before, leftOuts().size)
    }

    // The VPN running with logs on, and [destination] showing, its [content] tag on screen.
    private fun onRunningVpn(destination: Destination, content: String, block: (ActivityScenario<MainActivity>) -> Unit) {
        stopServiceProcess()
        NekoBox.startService(byUser = false)
        await("VPN connected", 60_000, { "VPN ${vpnConnected()}, log:\n${neko().takeLast(2000)}" }) { vpnConnected() && configs().isNotEmpty() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            await("the screen sees the VPN", 20_000) { DataStore.serviceState.connected }
            // The screen is built ahead, hidden: it shows once the transaction has run.
            scenario.onActivity {
                it.show(destination)
                it.supportFragmentManager.executePendingTransactions()
            }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(content)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(content).assertIsDisplayed()
            block(scenario)
        }
    }

    // Taps [control] to turn its [setting] [on]: saved, but the service builds nothing until Apply, which the drawer's
    // Apply bar offers (no message that an Undo could replace); then it builds a config.
    private fun tapAndApply(scenario: ActivityScenario<MainActivity>, control: SemanticsNodeInteraction, on: Boolean, setting: () -> Boolean) {
        val built = configs().size
        val tunnels = leftOuts().size
        control.performClick()
        compose.waitForIdle()
        assertEquals("the setting after a tap on ${control.fetchSemanticsNode().boundsInWindow}\n${compose.onAllNodes(isRoot()).printToString()}", on, setting())
        watch(1_500)
        assertEquals("the VPN reloaded before Apply", built, configs().size)
        assertEquals("the VPN took the apps before Apply", tunnels, leftOuts().size)
        assertTrue(vpnConnected())
        val apply = hasText(context.getString(R.string.apply)) and hasClickAction() and hasAnyAncestor(hasTestTag(HOME_APPLY_BAR))
        compose.onNode(apply).assertIsDisplayed()
        scenario.onActivity { activity ->
            val action = activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_action)
            assertFalse("Apply offered in a message too", action?.isShown == true && action.text.toString() == context.getString(R.string.apply))
        }
        compose.onNode(apply).performClick()
        await("a config built after Apply", 60_000) { configs().size > built && vpnConnected() }
    }

    // Read through the core, under the lock its writers and trims take, and straight from the file: on some runs one of
    // the two reads comes back empty (the test's own process may hold no log of its own).
    private fun neko() = String(SendLog.getNekoLog(Long.MAX_VALUE)) + "\n" + runCatching { File(context.cacheDir, "neko.log").readText() }.getOrDefault("")

    // Each line of a config or a tunnel, kept once seen: the core cuts the log back as it grows (the emulator's GL driver
    // writes there too), which can drop a line read earlier.
    private val seen = LinkedHashSet<String>()

    private fun read(): List<String> {
        for (pattern in listOf(CONFIG, LEFT_OUT)) pattern.findAll(neko()).forEach { seen += it.value }
        return seen.toList()
    }

    /** The size of every config the service built since it started, oldest first. */
    private fun configs() = read().mapNotNull { CONFIG.find(it)?.groupValues?.get(1)?.toInt() }

    /** How many apps each tunnel left out, of those that leave some out, oldest first. */
    private fun leftOuts() = read().mapNotNull { LEFT_OUT.find(it)?.groupValues?.get(1) }

    // Reads the log for [ms], so a line cut back meanwhile is still counted.
    private fun watch(ms: Long) {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            read()
            SystemClock.sleep(100)
        }
    }

    // The service process reads the log level when it starts; one started before setUp (by Room's invalidation service
    // or a broadcast) keeps its logs off. It is stopped; whatever starts it again starts it with logs on.
    private fun stopServiceProcess() {
        fun bg() = context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().firstOrNull { it.processName == "${context.packageName}:bg" }
        val old = bg()?.pid ?: return
        Process.killProcess(old)
        await("the service process to stop", 10_000) { bg()?.pid != old }
    }

    private fun vpnConnected() = context.getSystemService(ConnectivityManager::class.java).run {
        allNetworks.any { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }

    private fun await(what: String, timeoutMs: Long, state: () -> String = { "" }, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            // The rule's clock drives Compose: what the shell shows comes as it catches up.
            compose.waitForIdle()
            check(SystemClock.elapsedRealtime() < deadline) { "timed out waiting for $what ${state()}" }
            SystemClock.sleep(200)
        }
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { String(it.readBytes()) }

    private companion object {
        // The whole line, its time stamp too: two configs of one size are two lines.
        val CONFIG = Regex("^.*config_bytes=(\\d+).*$", RegexOption.MULTILINE)
        val LEFT_OUT = Regex("^.*VPN app routing: bypass (\\d+) packages.*$", RegexOption.MULTILINE)
    }
}
