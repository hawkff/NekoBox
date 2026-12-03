package xyz.nekobyte.nekobox.bg

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.IPv6Mode
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.api.LocalApiAccess
import xyz.nekobyte.nekobox.api.LocalApiService
import xyz.nekobyte.nekobox.bg.proto.UrlTest
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.debug.TailcatGateReceiver
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.ui.MainActivity
import xyz.nekobyte.nekobox.ui.TailcatRowStates
import java.io.File
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The service runs Tailcat profiles beside its selected one (plan W5): a profile made through the local API serves
 * the shell (UID 2000, in its apps) on a `tailcat serve` peer, its row test shows a latency through the service's own
 * sidecar, a stop leaves no child and no socket, inert profiles tell why in the notification and to the screens, a
 * granted app's reinstall reloads the VPN while an unrelated install does not, and a relay list that cannot be fetched
 * leaves the profile not ready and the VPN up. The harness puts the peer's address in files/tailcat-w5-peer.addr and
 * the probe apps in /data/local/tmp; nothing here prints the address or a key.
 */
@RunWith(AndroidJUnit4::class)
class TailcatServiceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val upstream = SocksUpstream("w5-upstream-ok")
    private val api = LocalApiAccess.fresh().copy(port = 19093)
    private var apiBefore: LocalApiAccess.Config? = null

    // Set once this test wrote its own API settings: a skipped test leaves the installation's as they are.
    private var apiInstalled = false
    private var connected = false
    private var activity: ActivityScenario<MainActivity>? = null
    private var groupId = 0L
    private var main = 0L
    private lateinit var address: String
    private var saved: Saved? = null

    private class Saved(val mode: String, val profile: Long, val asking: Boolean, val ipv6: Int, val lan: Boolean, val log: Int, val fakeIp: Boolean, val killSwitch: Boolean)

    // The service's states, each change as it reports it: a reload is a Stopping between two Connected.
    private val states = CopyOnWriteArrayList<BaseService.State>()
    private val watching = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_SHORTCUT)

    @Volatile private var service: INekoBoxService? = null
    private val watcher = object : NekoBoxConnection.Callback {
        override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
            states += state
        }

        override fun onServiceConnected(service: INekoBoxService) {
            this@TailcatServiceDeviceTest.service = service
        }
    }

    @Before
    fun setUp() {
        // This scenario owns a disposable emulator with peers on its instance, not a physical install.
        assumeTrue(Build.MODEL.contains("sdk_gphone") || Build.FINGERPRINT.startsWith("generic"))
        val peer = File(context.filesDir, "tailcat-w5-peer.addr")
        assumeTrue("no peer address", peer.isFile)
        address = peer.readText().trim()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        saved = Saved(DataStore.serviceMode, DataStore.selectedProxy, DataStore.askForBackgroundUse, DataStore.ipv6Mode, DataStore.bypassLan, DataStore.logLevel, DataStore.enableFakeDns, DataStore.killSwitch)
        runBlocking(Dispatchers.IO) {
            DataStore.serviceMode = Key.MODE_VPN
            DataStore.askForBackgroundUse = false
            // The core's log in cache/neko.log, for the harness to keep (scrubbed) when a step fails.
            DataStore.logLevel = 4
            DataStore.configurationStore.awaitWrites()
        }
        apiBefore = LocalApiAccess.read(context)
        LocalApiAccess.write(context, api)
        apiInstalled = true
        activity = ActivityScenario.launch(MainActivity::class.java)
        await("the local API") { runCatching { call("app.status").has("package") }.getOrDefault(false) }
        groupId = call("groups.create", JSONObject().put("name", "W5 Tailcat")).getLong("id")
        main = call(
            "profiles.create",
            JSONObject().put("groupId", groupId).put("type", 0)
                .put("configuration", JSONObject().put("name", "W5 upstream").put("serverAddress", "127.0.0.1").put("serverPort", upstream.port)),
        ).getLong("id")
        runBlocking(Dispatchers.IO) {
            DataStore.selectedProxy = main
            DataStore.configurationStore.awaitWrites()
        }
        watching.connect(context, watcher)
        connected = true
        await("the service binder") { service != null }
    }

    @After
    fun tearDown() {
        try {
            stopVpn()
        } finally {
            if (connected) watching.disconnect(context)
            upstream.close()
            try {
                if (groupId != 0L) call("groups.delete", JSONObject().put("id", groupId).put("confirm", true))
            } finally {
                if (apiInstalled) {
                    LocalApiAccess.write(context, apiBefore ?: api.copy(enabled = false))
                    context.stopService(Intent(context, LocalApiService::class.java))
                }
                activity?.close()
                runBlocking(Dispatchers.IO) {
                    saved?.let {
                        DataStore.serviceMode = it.mode
                        DataStore.selectedProxy = it.profile
                        DataStore.askForBackgroundUse = it.asking
                        DataStore.ipv6Mode = it.ipv6
                        DataStore.bypassLan = it.lan
                        DataStore.logLevel = it.log
                        DataStore.enableFakeDns = it.fakeIp
                        DataStore.killSwitch = it.killSwitch
                        DataStore.configurationStore.awaitWrites()
                    }
                }
            }
        }
    }

    // A Tailcat profile made as a client of the local API makes it: the address and the key go in its configuration.
    private fun tailcat(name: String, apps: List<String>, key: String? = null, relayList: String? = null): Long = call(
        "profiles.create",
        JSONObject().put("groupId", groupId).put("type", ProxyEntity.TYPE_TAILCAT).put(
            "configuration",
            JSONObject().put("name", name).put("address", address).put("apps", JSONArray(apps)).apply {
                key?.let { put("clientPrivateKey", it) }
                relayList?.let { put("derpMapUrl", it) }
            },
        ),
    ).getLong("id")

    private fun startVpn() {
        val before = states.size
        NekoBox.startService(main, byUser = false)
        await("the VPN to connect") { states.drop(before).contains(BaseService.State.Connected) }
    }

    private fun stopVpn() {
        if (DataStore.serviceState == BaseService.State.Stopped || service == null) return
        NekoBox.stopService(byUser = false)
        // The service's own word, twice: a kill switch retry passes through Stopped on its way to the next start.
        repeat(2) {
            await("the VPN to stop") { runCatching { service?.state }.getOrNull() == BaseService.State.Stopped.ordinal }
            SystemClock.sleep(1_000)
        }
    }

    private fun await(what: String, timeoutMillis: Long = 40_000, condition: () -> Boolean) = await({ what }, timeoutMillis, condition)

    private fun await(what: () -> String, timeoutMillis: Long = 40_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for ${what()}" }
            SystemClock.sleep(200)
        }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
        it.readBytes().toString(Charsets.UTF_8)
    }

    // One HTTP/1.0 request from the shell's UID (2000), by name, as an app in the profile's list makes it.
    private fun shellGet(host: String, port: Int): String {
        val (output, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
        ParcelFileDescriptor.AutoCloseOutputStream(input).use { it.write("printf 'GET / HTTP/1.0\\r\\nHost: $host\\r\\n\\r\\n' | nc -w 20 $host $port 2>&1\n".toByteArray()) }
        return ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun sidecars() = shell("pgrep -f libtailcat.so").lines().filter { it.isNotBlank() }.toSet()

    private fun tailcatStates(): JSONObject = JSONObject(checkNotNull(service).tailcatStates())

    // Android may add a group summary under the same id: every one of them is read.
    private fun notificationText() = context.getSystemService(NotificationManager::class.java).activeNotifications.filter { it.id == ServiceNotification.notificationId }.joinToString("\n") {
        listOfNotNull(it.notification.extras.getCharSequence(Notification.EXTRA_TEXT), it.notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)).joinToString("\n")
    }

    @Test
    fun aProfileMadeThroughTheApiServesTheShellItsRowTestShowsALatencyAndAStopLeavesNothing() {
        val key = runBlocking { TailcatTools.generateKey() }
        val mac = tailcat("W5 Mac", listOf("com.android.shell"), key = key.privateKey)
        startVpn()
        var answer = ""
        await({ "the shell to reach the computer's port, last answer: ${answer.take(300)}" }, 60_000) { shellGet("server.tailcat", 8080).also { answer = it }.contains("tailcat-w5-ok") }
        assertEquals("{}", tailcatStates().toString())

        // The row's test goes through the service's sidecar: no second child with the key, ever, while it runs.
        val running = sidecars()
        assertEquals(1, running.size)
        val seen = CopyOnWriteArrayList<Set<String>>()
        val testing = AtomicBoolean(true)
        val sampler = thread {
            while (testing.get()) {
                seen += sidecars()
                SystemClock.sleep(50)
            }
        }
        val profile = checkNotNull(ProfileDatabase.proxyDao.getById(mac))
        val latency = try {
            runBlocking(Dispatchers.IO) { UrlTest { service }.doTest(profile) }
        } finally {
            testing.set(false)
            sampler.join()
        }
        // A round trip of the status responder's discovery ping; on one host it can take under a millisecond.
        assertTrue("latency $latency", latency >= 0)
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.all { it == running })
        // Other traffic of the listed app keeps to the selected profile.
        assertTrue(shellGet("192.0.2.7", 80).contains("w5-upstream-ok"))
        assertTrue(upstream.asked.contains("192.0.2.7:80"))

        stopVpn()
        await("the sidecar to exit", 10_000) { sidecars().isEmpty() }
        val sockets = File(context.noBackupFilesDir, "tailcat").listFiles().orEmpty().filter { it.name.endsWith(".sock") }
        assertEquals(emptyList<File>(), sockets)
    }

    @Test
    fun aHeldOutboundRefusesTheFirstConnectionWhileItsSidecarStillServes() {
        val mac = tailcat("W5 Mac", listOf("com.android.shell"))
        startVpn()
        await("the shell to reach the computer's port", 60_000) { shellGet("server.tailcat", 8080).contains("tailcat-w5-ok") }
        val running = sidecars()
        // libcore alone holds the outbound, as the app does first on a package change; the sidecar keeps running.
        try {
            assertEquals("held", gate("admission", mac, "held"))
            assertFalse(shellGet("server.tailcat", 8080).contains("tailcat-w5-ok"))
            assertEquals(running, sidecars())
            assertTrue(File(context.noBackupFilesDir, "tailcat/$mac.sock").exists())
        } finally {
            // The hold is the process's, past this test's profile: a later profile under the same id gets the same tag.
            assertEquals("open", gate("admission", mac, "open"))
        }
        await("the shell to reach the computer's port again") { shellGet("server.tailcat", 8080).contains("tailcat-w5-ok") }
    }

    // The debug receiver in the service process; its answer is the broadcast's result data.
    private fun gate(command: String, profile: Long, mode: String): String? {
        val answer = CompletableFuture<String?>()
        val thread = HandlerThread("tailcat-w5-gate").apply { start() }
        try {
            val intent = Intent(context, TailcatGateReceiver::class.java).putExtra("command", command).putExtra("profile", profile.toString()).putExtra("mode", mode)
            val result = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    answer.complete(resultData)
                }
            }
            context.sendOrderedBroadcast(intent, null, result, Handler(thread.looper), Activity.RESULT_OK, null, null)
            return answer.get(30, TimeUnit.SECONDS)
        } finally {
            thread.quitSafely()
        }
    }

    @Test
    fun aSecondProfileWithTheSameKeyIsInertAndSaysWhyInTheNotificationAndToTheScreens() {
        val key = runBlocking { TailcatTools.generateKey() }
        tailcat("W5 Mac", listOf("com.android.shell"), key = key.privateKey)
        val twin = tailcat("W5 Twin", listOf("gate.probe.b"), key = key.privateKey)
        startVpn()
        val reason = context.getString(R.string.tailcat_key_shared, "W5 Mac")
        await("the service to name the inert profile") { tailcatStates().optString(twin.toString()) == reason }
        assertEquals(1, tailcatStates().length())
        await("the notification line") { notificationText().contains(context.getString(R.string.tailcat_inert_line, "W5 Twin", reason)) }
        // The screens: a bound main screen keeps what the row shows.
        await("the row's state") { TailcatRowStates.reasons[twin] == reason }
        assertEquals(1, sidecars().size)
        stopVpn()
        assertEquals("{}", tailcatStates().toString())
        await("the row's state to clear") { TailcatRowStates.reasons.isEmpty() }
    }

    @Test
    fun aGrantedAppsReinstallReloadsTheVpnAndAnUnrelatedInstallDoesNot() {
        tailcat("W5 Mac", listOf("com.android.shell", "gate.probe.a"), key = runBlocking { TailcatTools.generateKey() }.privateKey)
        startVpn()
        fun stops() = states.count { it == BaseService.State.Stopping }
        val before = stops()
        // gate.probe.b is no profile's: replacing it keeps the VPN as it is.
        assertTrue(shell("pm install -r -t /data/local/tmp/w5-probe-b.apk").contains("Success"))
        SystemClock.sleep(3_000)
        assertEquals(before, stops())
        assertEquals(BaseService.State.Connected, states.last())

        // Its UID is free from now on: Android may give it to the next app it installs.
        assertTrue(shell("pm uninstall gate.probe.a").contains("Success"))
        await("a reload after the removal") { stops() == before + 1 && states.last() == BaseService.State.Connected }
        SystemClock.sleep(2_000)
        assertEquals(before + 1, stops())
        // Installed again under the UID Android picks now: the config built without it reloads once more.
        assertTrue(shell("pm install -t /data/local/tmp/w5-probe-a.apk").contains("Success"))
        await("a reload after the install") { stops() == before + 2 && states.last() == BaseService.State.Connected }
    }

    @Test
    fun aGrantedAppsRemovalRefusesTheProfileAtOnceAndTheRebuildServesItAgain() {
        val mac = tailcat("W5 Mac", listOf("com.android.shell", "gate.probe.a"))
        startVpn()
        await("the shell to reach the computer's port", 60_000) { shellGet("server.tailcat", 8080).contains("tailcat-w5-ok") }
        fun stops() = states.count { it == BaseService.State.Stopping }
        val before = stops()
        val applying = context.getString(R.string.tailcat_apps_changing)
        // gate.probe.a's UID is free from now on: the profile is refused before anything is rebuilt.
        assertTrue(shell("pm uninstall gate.probe.a").contains("Success"))
        var stopsWhenHeld = -1
        await("the profile to be held") { (tailcatStates().optString(mac.toString()) == applying).also { if (it) stopsWhenHeld = stops() } }
        assertEquals(before, stopsWhenHeld)
        assertFalse(shellGet("server.tailcat", 8080).contains("tailcat-w5-ok"))
        await("the rebuild") { stops() == before + 1 && states.last() == BaseService.State.Connected }
        await("the shell to reach the computer's port again", 60_000) { shellGet("server.tailcat", 8080).contains("tailcat-w5-ok") }
        assertTrue(shell("pm install -t /data/local/tmp/w5-probe-a.apk").contains("Success"))
        await("the rebuild for the new install") { stops() == before + 2 && states.last() == BaseService.State.Connected }
    }

    @Test
    fun aRelayListThatCannotBeFetchedLeavesTheProfileNotReadyAndTheVpnUp() {
        // A name no resolver answers: the sidecar asks the core's Direct DNS for it and gets nothing.
        val mac = tailcat("W5 Mac", listOf("com.android.shell"), relayList = "https://relay-list.invalid/derpmap.json")
        startVpn()
        // The tunnel starts with the first connection; the list fetch fails it.
        assertFalse(shellGet("server.tailcat", 8080).contains("tailcat-w5-ok"))
        val reason = context.getString(R.string.tailcat_relay_list_unavailable)
        await("the relay list state") { tailcatStates().optString(mac.toString()) == reason }
        await("the notification line") { notificationText().contains(context.getString(R.string.tailcat_inert_line, "W5 Mac", reason)) }
        // The VPN and everything else on it carry on.
        assertEquals(BaseService.State.Connected, states.last())
        assertTrue(shellGet("192.0.2.8", 80).contains("w5-upstream-ok"))
        // The next connection fetches the list again, and fails the same way.
        assertFalse(shellGet("server.tailcat", 8080).contains("tailcat-w5-ok"))
        assertEquals(reason, tailcatStates().optString(mac.toString()))
        assertEquals(1, sidecars().size)
    }

    @Test
    fun inIpv6OnlyModeTheVpnRoutesServerTailcatsFakeIpRangeBesideLanBypass() {
        tailcat("W5 Mac", listOf("com.android.shell"))
        // FakeIP on: the whole IPv6 range; off: the four addresses server.tailcat takes.
        for ((fakeIp, range) in listOf(true to "fc00::/18", false to "fc00::/126")) {
            runBlocking(Dispatchers.IO) {
                DataStore.ipv6Mode = IPv6Mode.ONLY
                DataStore.bypassLan = true
                DataStore.enableFakeDns = fakeIp
                DataStore.configurationStore.awaitWrites()
            }
            startVpn()
            // Android puts the VPN's routes in place a moment after the interface itself.
            var routes = emptyList<String>()
            await({ "the route $range, now: ${routes.joinToString("; ")}" }, 10_000) {
                routes = shell("ip -6 route show table all").lines().filter { "tun" in it }
                routes.any { it.startsWith("$range dev tun") }
            }
            stopVpn()
        }
    }

    @Test
    fun theKillSwitchsTunnelBeforeAnyConfigRoutesTheIpv6FakeIpRangeBesideLanBypass() {
        runBlocking(Dispatchers.IO) {
            DataStore.ipv6Mode = IPv6Mode.ONLY
            DataStore.bypassLan = true
            DataStore.killSwitch = true
            DataStore.configurationStore.awaitWrites()
        }
        // No config ever runs: a full custom configuration that is not JSON fails its build, and the kill switch keeps its
        // bare tunnel. A Tailcat profile is in the config builder's lists.
        tailcat("W5 Mac", listOf("com.android.shell"))
        val broken = runBlocking(Dispatchers.IO) {
            ProfileManager.createProfile(
                groupId,
                ConfigBean().apply {
                    name = "W6 broken"
                    type = 0
                    config = "{"
                },
            ).id
        }
        val before = states.size
        NekoBox.startService(broken, byUser = false)
        var routes = emptyList<String>()
        await({ "the bare tunnel's routes, now: ${routes.joinToString("; ")}" }) {
            routes = shell("ip -6 route show table all").lines().filter { "tun" in it }
            routes.any { it.startsWith("fc00::/18 dev tun") }
        }
        // The build failed long before this; the kill switch still holds the tunnel, blocking, with the same routes. Its
        // retry passes through Stopping and Stopped with the tunnel kept, so the state is awaited.
        SystemClock.sleep(2_000)
        assertTrue(shell("ip -6 route show table all").lines().any { it.startsWith("fc00::/18 dev tun") })
        await("the kill switch's hold") { DataStore.serviceState == BaseService.State.Connecting }
        assertFalse(states.drop(before).contains(BaseService.State.Connected))
    }

    // The VPN's tunnels by index and name ("12: tun0"); the emulator's tunl0 is none.
    private fun tunnels() = shell("ip -o link").lines().mapNotNull { Regex("^(\\d+: tun\\d+)[:@]").find(it)?.groupValues?.get(1) }.toSet()

    // A start naming a Tailcat profile is refused before anything changes, also with the kill switch: stopped, no
    // tunnel appears and no state changes; running, the tunnel and the connection stay as they are. The selection stays.
    @Test
    fun aStartNamingATailcatProfileTouchesNoTraffic() {
        runBlocking(Dispatchers.IO) {
            DataStore.killSwitch = true
            DataStore.configurationStore.awaitWrites()
        }
        val mac = tailcat("W6 Mac", listOf("com.android.shell"))
        assertEquals(emptySet<String>(), tunnels())
        // Automated and manual starts alike: a manual one would prepare the VPN, and ask for consent, before starting.
        for (byUser in listOf(false, true)) {
            val before = states.size
            NekoBox.startService(mac, byUser = byUser)
            repeat(25) {
                assertEquals(emptySet<String>(), tunnels())
                SystemClock.sleep(200)
            }
            assertEquals(emptyList<BaseService.State>(), states.drop(before))
            assertEquals(BaseService.State.Stopped, DataStore.serviceState)
            assertEquals(main, DataStore.selectedProxy)
        }

        startVpn()
        val running = tunnels()
        assertTrue(running.isNotEmpty())
        for (byUser in listOf(false, true)) {
            val before = states.size
            NekoBox.startService(mac, byUser = byUser)
            repeat(25) {
                assertEquals(running, tunnels())
                SystemClock.sleep(200)
            }
            assertEquals(emptyList<BaseService.State>(), states.drop(before))
            assertEquals(BaseService.State.Connected, DataStore.serviceState)
            assertEquals(main, DataStore.selectedProxy)
        }
    }

    // Plan W7's done check: the code `tailcat serve --qr` prints, read by the scanner's decoder and imported as the
    // scanner imports it, is a profile that serves the shell once it is in its apps. The harness turns the printed
    // blocks into files/tailcat-w7-peer-qr.png.
    @Test
    fun theCodeTailcatServePrintsImportsAProfileThatServesTheShell() {
        val image = File(context.filesDir, "tailcat-w7-peer-qr.png")
        assumeTrue("no printed code", image.isFile)
        val scanner = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
        val text = try {
            Tasks.await(scanner.process(InputImage.fromBitmap(BitmapFactory.decodeFile(image.path), 0))).firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
        } finally {
            scanner.close()
        }
        // Compared without printing either.
        assertTrue("the code holds the peer's address", text == address)
        val beans = runBlocking(Dispatchers.IO) { RawUpdater.parseRaw(text!!) }.orEmpty()
        assertEquals(listOf(TailcatBean::class.java), beans.map { it.javaClass })
        runBlocking(Dispatchers.IO) { ProfileManager.createProfiles(groupId, beans) }
        val mac = ProfileDatabase.proxyDao.getByGroup(groupId).single { it.type == ProxyEntity.TYPE_TAILCAT }.id
        call("profiles.update", JSONObject().put("id", mac).put("configuration", JSONObject().put("apps", JSONArray(listOf("com.android.shell")))))
        startVpn()
        var answer = ""
        await({ "the shell to reach the computer's port, last answer: ${answer.take(300)}" }, 60_000) { shellGet("server.tailcat", 8080).also { answer = it }.contains("tailcat-w5-ok") }
    }

    private fun call(operation: String, parameters: JSONObject = JSONObject()): JSONObject {
        val response = JSONObject(exchange("POST /v1/$operation", parameters.toString()))
        // The API's error carries no configuration; the address stays out of the failure text.
        check(!response.has("error")) { "$operation: ${response.getJSONObject("error").optString("code")}" }
        return response.getJSONObject("result")
    }

    /**
     * One HTTP/1.0 exchange over a plain socket. The test runs in the app's process, whose network security policy
     * refuses cleartext to every host; a socket is outside that policy, as the API's clients in other apps are.
     */
    private fun exchange(request: String, body: String): String {
        Socket("127.0.0.1", api.port).use { socket ->
            socket.soTimeout = 30_000
            val payload = body.toByteArray()
            val head = "$request HTTP/1.0\r\nHost: 127.0.0.1:${api.port}\r\nAuthorization: Bearer ${api.token}\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\n\r\n"
            socket.getOutputStream().apply { write(head.toByteArray() + payload) }.flush()
            return socket.getInputStream().readBytes().toString(Charsets.UTF_8).substringAfter("\r\n\r\n")
        }
    }
}
