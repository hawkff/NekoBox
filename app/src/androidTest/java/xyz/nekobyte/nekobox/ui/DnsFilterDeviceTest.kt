package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import libcore.Libcore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.dns.DnsDownload
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsRulePair
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.DnsSources
import xyz.nekobyte.nekobox.dns.SourceFailure
import xyz.nekobyte.nekobox.dns.checkDnsCoverage
import xyz.nekobyte.nekobox.dns.checkSiteEch
import xyz.nekobyte.nekobox.dns.dnsCoveragePath
import xyz.nekobyte.nekobox.dns.fetchDnsList
import xyz.nekobyte.nekobox.firewall.FIREWALL_POLICY
import xyz.nekobyte.nekobox.firewall.FirewallHistory
import xyz.nekobyte.nekobox.firewall.FirewallPolicy
import xyz.nekobyte.nekobox.firewall.FirewallSwitch
import xyz.nekobyte.nekobox.fmt.StandaloneDnsConfig
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.net.VpnSocketFactory
import xyz.nekobyte.nekobox.utils.Telemetry
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Offline by default. Pass -e dnsOnline true on a disposable emulator to exercise DNS over HTTPS and direct traffic. */
@RunWith(AndroidJUnit4::class)
class DnsFilterDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val online = InstrumentationRegistry.getArguments().getString("dnsOnline") == "true"
    private val query = byteArrayOf(0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 7) +
        "blocked".toByteArray() + byteArrayOf(7) + "example".toByteArray() + byteArrayOf(0, 0, 1, 0, 1)

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what: ${DataStore.serviceState}" }
            SystemClock.sleep(150)
        }
    }

    private fun udp(server: String, request: ByteArray = query) = DatagramSocket().use { socket ->
        socket.soTimeout = if (online) 15_000 else 4000
        socket.connect(InetAddress.getByName(server), 53)
        socket.send(DatagramPacket(request, request.size))
        val packet = DatagramPacket(ByteArray(1024), 1024)
        socket.receive(packet)
        packet.data.copyOf(packet.length)
    }

    private fun tcp(server: String, connection: Socket = Socket()) = connection.use { socket ->
        socket.soTimeout = 4000
        socket.connect(InetSocketAddress(server, 53), 4000)
        DataOutputStream(socket.getOutputStream()).apply {
            writeShort(query.size)
            write(query)
            flush()
        }
        val input = DataInputStream(socket.getInputStream())
        ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
    }

    private fun checkOnline(mode: DnsMode) {
        val allowed = query.copyOf(13) + "example".toByteArray() + byteArrayOf(3) + "org".toByteArray() + byteArrayOf(0, 0, 1, 0, 1)
        val reply = udp(StandaloneDnsConfig.SERVER4, allowed)
        assertEquals(0, reply[3].toInt() and 15)
        assertTrue(reply[7].toInt() > 0)
        if (mode == DnsMode.FULL_LOCAL) {
            val connection = URL("https://example.org/").openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                assertEquals(200, connection.responseCode)
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun assertBlocked(reply: ByteArray) {
        assertTrue(reply.size >= query.size)
        assertEquals(0x12, reply[0].toInt())
        assertEquals(0x34, reply[1].toInt())
        assertEquals(0x80, reply[2].toInt() and 0x80)
        assertEquals(0, reply[3].toInt() and 15)
        assertEquals(0, reply[6].toInt() or reply[7].toInt())
    }

    @Test
    fun globalProfileFiltersWithRoutingDisabledAndRespectsHistoryConsent() {
        assumeTrue(Build.MODEL.startsWith("sdk_gphone") && Build.VERSION.SDK_INT >= 29)
        assumeTrue(DataStore.selectedProxy == 0L && DnsSettings.mode == DnsMode.PROFILE && !DnsSettings.enabled && !DnsSettings.history && DnsSettings.deny.isEmpty())
        val ask = DataStore.askForBackgroundUse
        val mode = DataStore.serviceMode
        val global = DataStore.globalMode
        val routing = DataStore.enableDnsRouting
        val current = DataStore.currentProfile
        val fake = DataStore.enableFakeDns
        val exemptions = DnsSettings.apps
        assumeTrue(DnsSettings.appRules().isEmpty())
        val group = runBlocking(Dispatchers.IO) { GroupManager.createGroup(ProxyGroup(name = "DNS capture")).id }
        try {
            shell("appops set ${context.packageName} ACTIVATE_VPN allow")
            val profile = runBlocking(Dispatchers.IO) {
                ProfileManager.createProfile(
                    group,
                    SOCKSBean().apply {
                        name = "Offline"
                        serverAddress = "127.0.0.1"
                        serverPort = 9
                    },
                )
            }
            DataStore.askForBackgroundUse = false
            DataStore.serviceMode = Key.MODE_VPN
            DataStore.globalMode = true
            DataStore.enableFakeDns = true
            DnsSettings.apps = ""
            DataStore.enableDnsRouting = false
            DataStore.selectedProxy = profile.id
            DnsSettings.enabled = true
            DnsSettings.deny = "blocked.example"
            runBlocking { DataStore.configurationStore.awaitWrites() }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("service binding") { DataStore.serviceState == BaseService.State.Stopped }
                scenario.onActivity { it.connectOrStop() }
                await("profile") { DataStore.serviceState.connected }
                assertBlocked(udp(VpnService.PRIVATE_VLAN4_ROUTER))
                runBlocking { DnsHistory.setEnabled(true) }
                await("encrypted decision") {
                    assertBlocked(tcp(VpnService.PRIVATE_VLAN4_ROUTER))
                    SystemClock.sleep(500)
                    runBlocking { DnsHistory.snapshot(true, true).entries.any { it.domain == "blocked.example" && it.blocked && it.rule == "blocked.example" } }
                }
                runBlocking {
                    DnsHistory.setRetention(1)
                    assertEquals(1, DnsHistory.snapshot(false, false).hours)
                    DnsHistory.clear()
                    assertTrue(DnsHistory.snapshot(true, false).entries.none { it.domain == "blocked.example" })
                }
                scenario.onActivity { it.connectOrStop() }
                await("profile stop") { DataStore.serviceState == BaseService.State.Stopped }

                val grant = DnsRulePair(allow = "blocked.example")
                runBlocking { assertTrue(DnsSettings.saveRules(context.packageName, DnsRulePair(), grant)) }
                scenario.onActivity { it.connectOrStop() }
                await("app rule") { DataStore.serviceState.connected }
                assertEquals(1, tcp(VpnService.PRIVATE_VLAN4_ROUTER)[7].toInt())
                scenario.onActivity { it.connectOrStop() }
                await("app rule stopped") { DataStore.serviceState == BaseService.State.Stopped }
                runBlocking { assertTrue(DnsSettings.saveRules(context.packageName, grant, DnsRulePair())) }

                // The same app now gets the profile's FakeDNS answer instead of a local block.
                DnsSettings.apps = context.packageName
                runBlocking { DataStore.configurationStore.awaitWrites() }
                scenario.onActivity { it.connectOrStop() }
                await("profile with app exemption") { DataStore.serviceState.connected }
                val unfiltered = tcp(VpnService.PRIVATE_VLAN4_ROUTER)
                assertEquals(1, unfiltered[7].toInt())
                assertEquals(198, unfiltered[unfiltered.size - 4].toInt() and 255)
                scenario.onActivity { it.connectOrStop() }
                await("exempt profile stop") { DataStore.serviceState == BaseService.State.Stopped }
            }
        } finally {
            NekoBox.stopService()
            runBlocking(Dispatchers.IO) {
                DnsHistory.setEnabled(false)
                GroupManager.deleteGroup(group)
                DataStore.currentProfile = current
                DataStore.enableFakeDns = fake
                DnsSettings.apps = exemptions
                DnsSettings.saveRules(context.packageName, DnsSettings.rulesFor(context.packageName), DnsRulePair())
                DataStore.selectedProxy = 0L
                DataStore.serviceMode = mode
                DataStore.askForBackgroundUse = ask
                DataStore.globalMode = global
                DataStore.enableDnsRouting = routing
                DnsSettings.enabled = false
                DnsSettings.deny = ""
                DataStore.configurationStore.awaitWrites()
            }
            shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }

    @Test
    fun disconnectKeepsLocalProtectionUntilReconnectOrStop() {
        assumeTrue(Build.MODEL.startsWith("sdk_gphone") && Build.VERSION.SDK_INT >= 29)
        assumeTrue(DataStore.selectedProxy == 0L && DnsSettings.mode == DnsMode.PROFILE && !DnsSettings.enabled && !DnsSettings.keepProtection)
        assumeTrue(DnsSettings.endpoint == null && DnsSettings.deny.isEmpty() && DnsSettings.apps.isBlank())
        val ask = DataStore.askForBackgroundUse
        val mode = DataStore.serviceMode
        val current = DataStore.currentProfile
        val kill = DataStore.killSwitch
        val store = DataStore.configurationStore
        assumeTrue(store.getString(FIREWALL_POLICY) == null && !FirewallHistory.enabled)
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val group = runBlocking(Dispatchers.IO) { GroupManager.createGroup(ProxyGroup(name = "Local protection")).id }
        try {
            shell("appops set ${context.packageName} ACTIVATE_VPN allow")
            val profiles = runBlocking(Dispatchers.IO) {
                listOf(9, 10).map { port ->
                    ProfileManager.createProfile(
                        group,
                        SOCKSBean().apply {
                            name = "Offline $port"
                            serverAddress = "127.0.0.1"
                            serverPort = port
                        },
                    ).id
                }
            }
            DataStore.askForBackgroundUse = false
            DataStore.serviceMode = Key.MODE_VPN
            DataStore.killSwitch = false
            DataStore.selectedProxy = profiles.first()
            DnsSettings.endpoint = DnsEndpoint("https://resolver.example/dns-query", "192.0.2.20")
            DnsSettings.deny = "blocked.example"
            runBlocking { DnsSettings.setKeepProtection(true) }
            DnsSettings.enabled = true
            store.putString(FIREWALL_POLICY, FirewallPolicy(setOf(FirewallSwitch.UDP)).encode())
            runBlocking {
                FirewallHistory.setEnabled(true)
                store.awaitWrites()
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("service binding") { DataStore.serviceState == BaseService.State.Stopped }
                lateinit var binder: INekoBoxService
                scenario.onActivity { binder = requireNotNull(it.connection.service) }
                fun toggle() = scenario.onActivity { it.connectOrStop() }
                assertTrue(binder.stoppedWithoutTunnel())
                toggle()
                await("filtered profile") { DataStore.serviceState.connected && binder.runningProfileId == profiles.first() }
                await("VPN as the default network") { runBlocking { NetworkAutomation.ownVpnCarriesThisApp() } }
                val vpn = checkNotNull(NekoBox.connectivity.activeNetwork)
                val guarded = VpnSocketFactory(profileOnly = true) { vpn }
                assertBlocked(tcp(VpnService.PRIVATE_VLAN4_ROUTER, guarded.createSocket()))
                assertBlocked(udp(VpnService.PRIVATE_VLAN4_ROUTER))
                fun local() {
                    toggle()
                    await("automatic local tunnel") { DataStore.serviceState.connected && DnsSettings.protectingLocally && binder.localProtection }
                    assertEquals(-1L, binder.runningProfileId)
                    assertEquals(DnsMode.PROFILE, DnsSettings.selectedMode)
                    assertFalse(Telemetry.tunnelUp())
                    assertTrue(runCatching { guarded.checkedNetwork() }.isFailure)
                    assertEquals(vpn, NekoBox.connectivity.activeNetwork)
                    val link = checkNotNull(NekoBox.connectivity.getLinkProperties(vpn))
                    assertTrue(link.linkAddresses.any { it.address.hostAddress == StandaloneDnsConfig.CLIENT4 })
                    assertTrue(link.dnsServers.any { it.hostAddress == StandaloneDnsConfig.SERVER4 })
                    assertBlocked(udp(StandaloneDnsConfig.SERVER4))
                }
                local()
                assertEquals(profiles.first(), DataStore.selectedProxy)
                val stale = runBlocking {
                    runCatching { fetchDnsList("https://rules.invalid/list", context.cacheDir, null, null, vpn, 100, profileOnly = true) }.exceptionOrNull()
                }
                assertEquals(R.string.dns_download_connect, (stale as? SourceFailure)?.resource)
                DatagramSocket().use { socket ->
                    socket.send(DatagramPacket(byteArrayOf(1), 1, InetAddress.getByName("192.0.2.44"), 5012))
                }
                await("local firewall denial") {
                    runBlocking { FirewallHistory.entries(null)?.entries?.any { it.reason == "udp" && it.ip == "192.0.2.44" && it.port == 5012 } == true }
                }
                scenario.recreate()
                await("rebound to the local tunnel") { DataStore.serviceState.connected }
                scenario.onActivity { binder = requireNotNull(it.connection.service) }
                assertTrue(DnsSettings.protectingLocally)
                scenario.onActivity { it.show(Destination.Dns) }
                val picker = hasTestTag("dns_mode_picker")
                compose.waitUntil(5_000) { compose.onAllNodes(picker).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(picker).assert(hasText(context.getString(R.string.dns_mode_full)))
                    .assert(hasText(context.getString(R.string.dns_service_direct))).assert(!hasClickAction())
                compose.onNode(hasTestTag("dns_keep_protection")).assert(hasText(context.getString(R.string.dns_protection_running_hint)))
                scenario.onActivity { it.show(Destination.Home) }
                toggle()
                await("same profile") { DataStore.serviceState.connected && !DnsSettings.protectingLocally && binder.runningProfileId == profiles.first() }
                val resumed = checkNotNull(NekoBox.connectivity.getLinkProperties(vpn))
                assertTrue(resumed.linkAddresses.any { it.address.hostAddress == VpnService.PRIVATE_VLAN4_CLIENT })
                assertTrue(resumed.dnsServers.any { it.hostAddress == VpnService.PRIVATE_VLAN4_ROUTER })
                assertBlocked(udp(VpnService.PRIVATE_VLAN4_ROUTER))
                local()
                DnsSettings.enabled = false
                runBlocking { DataStore.configurationStore.awaitWrites() }
                // The saved pick alone must not replace the target of an explicit connection request.
                NekoBox.resumeSelectedProfile(profiles.last())
                await("other profile") { DataStore.serviceState.connected && !DnsSettings.protectingLocally && binder.runningProfileId == profiles.last() }
                assertEquals(profiles.first(), DataStore.selectedProxy)
                assertEquals(null, binder.dnsListRevision)
                assertEquals(vpn, NekoBox.connectivity.activeNetwork)
                // A pick dispatched late, after the handoff, switches the running server.
                NekoBox.resumeSelectedProfile(profiles.first())
                await("late pick") { DataStore.serviceState.connected && binder.runningProfileId == profiles.first() }
                local()
                assertFalse(DnsSettings.enabled)
                val stop = hasTestTag(STATS) and hasClickAction()
                compose.waitUntil(5_000) { compose.onAllNodes(stop).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(stop).assert(hasText(context.getString(R.string.dns_protection_active))).performClick()
                compose.onNode(hasText(context.getString(R.string.dns_protection_stop_hint))).assertExists()
                compose.onNode(hasText(context.getString(R.string.stop)) and hasClickAction()).performClick()
                await("explicit stop") { DataStore.serviceState == BaseService.State.Stopped && binder.stoppedWithoutTunnel() }
                await("VPN slot released") { NekoBox.connectivity.getNetworkCapabilities(vpn) == null }
                assertFalse(DnsSettings.protectingLocally)
                assertTrue(DnsSettings.keepProtection)
            }
        } finally {
            NekoBox.stopService()
            runBlocking(Dispatchers.IO) {
                if (FirewallHistory.enabled) FirewallHistory.setEnabled(false)
                store.putString(FIREWALL_POLICY, null)
                GroupManager.deleteGroup(group)
                DataStore.currentProfile = current
                DataStore.selectedProxy = 0L
                DataStore.killSwitch = kill
                DataStore.serviceMode = mode
                DataStore.askForBackgroundUse = ask
                DnsSettings.enabled = false
                DnsSettings.setKeepProtection(false)
                DnsSettings.deny = ""
                DnsSettings.endpoint = null
                DataStore.configurationStore.awaitWrites()
            }
            shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }

    @Test
    fun onlyTrustedSourcesCanSupplyAnswersAndAdvertiseEch() {
        assumeTrue(Build.MODEL.startsWith("sdk_gphone") && Build.VERSION.SDK_INT >= 29)
        assumeTrue(DataStore.selectedProxy == 0L && DnsSettings.mode == DnsMode.PROFILE && !DnsSettings.enabled && !DnsSettings.history)
        assumeTrue(DnsSettings.endpoint == null && DnsSettings.secondary == null && DnsSources.read().isEmpty())
        assumeTrue(DnsSettings.allow.isBlank() && DnsSettings.deny.isBlank() && DnsSettings.apps.isBlank() && DnsSettings.appRules().isEmpty())
        val ask = DataStore.askForBackgroundUse
        val mode = DataStore.serviceMode
        val config = "AEb+DQBCAAAgACAHo3y8FCCTyLdV3BsQ6Gy0JjdK0WqoU+0L38CyuG0cfAAMAAEAAQABAAIAAQADAAtleGFtcGxlLmNvbQAA"
        val host = "ech.example.org"
        fun rewritten() = JSONObject(Libcore.inspectDnsFilter(DnsSettings.policyJson(), host, -1, "HTTPS")).optBoolean("rewritten")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        try {
            DataStore.askForBackgroundUse = false
            DataStore.serviceMode = Key.MODE_VPN
            DnsSettings.endpoint = DnsEndpoint("https://resolver.example/dns-query", "192.0.2.20")
            runBlocking(Dispatchers.IO) {
                // First-run routing rules would mark Apply pending and disable the site check mid-query.
                ProfileManager.getRules()
                DnsSettings.selectMode(DnsMode.FULL_LOCAL, false)
                DnsSources.install(
                    name = "Synthetic DNS",
                    url = "https://lists.example/test",
                    fetch = { _, file, _, _, _, _ ->
                        file.writeText("||$host^${'$'}dnsrewrite=NOERROR;HTTPS;1 . ech=$config\n||blocked.example^${'$'}dnsrewrite=192.0.2.48")
                        DnsDownload(false, null, null)
                    },
                )
                assertFalse(rewritten())
                val source = DnsSources.read().single()
                assertEquals(2, source.rewriteCount)
                DnsSources.setRewrites(source, true)
                assertTrue(rewritten())
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("service binding") { DataStore.serviceState == BaseService.State.Stopped }
                lateinit var binder: INekoBoxService
                scenario.onActivity {
                    binder = requireNotNull(it.connection.service)
                    it.connectOrStop()
                }
                await("trusted list") { DataStore.serviceState.connected }
                val address = udp(StandaloneDnsConfig.SERVER4)
                assertEquals(1, address[7].toInt())
                assertEquals(48, address.last().toInt())
                await("VPN DNS") {
                    val network = dnsCoveragePath().network ?: return@await false
                    runBlocking { checkDnsCoverage(binder, network) }
                }
                assertFalse(ServiceReload.pending.value)
                val outcome = runBlocking { checkSiteEch(host, binder) }
                assertEquals(R.string.site_ech_https, outcome.message)
                scenario.onActivity { it.connectOrStop() }
                await("stop") { DataStore.serviceState == BaseService.State.Stopped }
            }
            runBlocking(Dispatchers.IO) {
                DnsSources.setRewrites(DnsSources.read().single(), false)
                assertFalse(rewritten())
            }
        } finally {
            NekoBox.stopService()
            runBlocking(Dispatchers.IO) {
                DnsSources.read().filter { it.url == "https://lists.example/test" }.forEach { DnsSources.remove(it.id) }
                DnsSettings.selectMode(DnsMode.PROFILE, false)
                DnsSettings.endpoint = null
                DataStore.askForBackgroundUse = ask
                DataStore.serviceMode = mode
                DataStore.configurationStore.awaitWrites()
            }
            shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }

    @Test
    fun localModesFilterCapturedDnsWithoutAProfile() {
        assumeTrue(Build.MODEL.startsWith("sdk_gphone") && Build.VERSION.SDK_INT >= 29)
        assumeTrue(DataStore.selectedProxy == 0L && DnsSettings.mode == DnsMode.PROFILE && !DnsSettings.history && DnsSettings.deny.isEmpty())
        val previous = DnsSettings.endpoint
        assumeTrue(DnsSettings.secondary == null)
        val ask = DataStore.askForBackgroundUse
        val kill = DataStore.killSwitch
        val serviceMode = DataStore.serviceMode
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        try {
            DataStore.askForBackgroundUse = false
            DataStore.killSwitch = true
            DataStore.serviceMode = Key.MODE_VPN
            DnsSettings.endpoint = if (online) {
                DnsEndpoint("https://dns.quad9.net/dns-query", "9.9.9.9")
            } else {
                DnsEndpoint("https://resolver.example/dns-query", "192.0.2.20")
            }
            DnsSettings.deny = "blocked.example"
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("service binding") { DataStore.serviceState == BaseService.State.Stopped }
                lateinit var binder: INekoBoxService
                scenario.onActivity { binder = requireNotNull(it.connection.service) }
                for (mode in listOf(DnsMode.DNS_ONLY, DnsMode.FULL_LOCAL)) {
                    runBlocking { DataStore.configurationStore.awaitWrites() }
                    assertTrue(binder.selectDnsMode(DnsSettings.mode.name, mode.name, mode == DnsMode.DNS_ONLY))
                    runBlocking { DataStore.configurationStore.refreshSuspend() }
                    assertEquals(mode, DnsSettings.mode)
                    scenario.onActivity { it.connectOrStop() }
                    await("$mode connection") { DataStore.serviceState.connected }
                    assertFalse(binder.selectDnsMode(mode.name, DnsMode.PROFILE.name, false))
                    assertFalse(Telemetry.tunnelUp())
                    assertEquals(0L, DataStore.selectedProxy)
                    assertTrue(DataStore.killSwitch)
                    assertBlocked(udp(StandaloneDnsConfig.SERVER4))
                    assertBlocked(tcp(StandaloneDnsConfig.SERVER4))
                    assertBlocked(udp(StandaloneDnsConfig.SERVER6))
                    if (online) {
                        checkOnline(mode)
                        assertTrue(binder.checkEncryptedResolver(false))
                        assertFalse(binder.checkEncryptedResolver(true))
                        val network = checkNotNull(dnsCoveragePath().network) { "Run the emulator with Private DNS off" }
                        assertTrue("Android TXT probe did not reach the $mode filter", runBlocking { checkDnsCoverage(binder, network) })
                    }
                    await("local decisions") { runBlocking { DnsHistory.snapshot(false, false).counts.blocked >= 3 } }
                    assertTrue(runBlocking { DnsHistory.snapshot(true, false).entries.isEmpty() })
                    if (mode == DnsMode.DNS_ONLY) {
                        DnsSettings.deny = "invalid rule"
                        runBlocking { DataStore.configurationStore.awaitWrites() }
                        NekoBox.reloadService()
                        await("failed reload") { DataStore.serviceState == BaseService.State.Connecting }
                        SystemClock.sleep(1200)
                        assertTrue(DataStore.serviceState.canStop)
                        assertFalse(binder.stoppedWithoutTunnel())
                        DnsSettings.deny = "blocked.example"
                    }
                    scenario.onActivity { it.connectOrStop() }
                    await("$mode stop") { DataStore.serviceState == BaseService.State.Stopped }
                }
                if (online) {
                    // A refused local TLS connection forces the second encrypted transport.
                    val working = DnsSettings.endpoint
                    DnsSettings.endpoint = DnsEndpoint("tls://resolver.example:9", "127.0.0.1")
                    DnsSettings.secondary = working
                    runBlocking { DataStore.configurationStore.awaitWrites() }
                    scenario.onActivity { it.connectOrStop() }
                    await("encrypted backup") { DataStore.serviceState.connected }
                    assertFalse(binder.checkEncryptedResolver(false))
                    assertTrue(binder.checkEncryptedResolver(true))
                    checkOnline(DnsMode.FULL_LOCAL)
                    scenario.onActivity { it.connectOrStop() }
                    await("encrypted backup stopped") { DataStore.serviceState == BaseService.State.Stopped }
                }
            }
        } finally {
            NekoBox.stopService()
            runBlocking { DnsSettings.selectMode(DnsMode.PROFILE, false) }
            DnsSettings.deny = ""
            DnsSettings.secondary = null
            DnsSettings.endpoint = previous
            DataStore.serviceMode = serviceMode
            DataStore.askForBackgroundUse = ask
            DataStore.killSwitch = kill
            runBlocking { DataStore.configurationStore.awaitWrites() }
            shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }
}
