package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.firewall.FIREWALL_POLICY
import xyz.nekobyte.nekobox.firewall.FirewallHistory
import xyz.nekobyte.nekobox.firewall.FirewallPolicy
import xyz.nekobyte.nekobox.firewall.FirewallSwitch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

@RunWith(AndroidJUnit4::class)
class FirewallDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun vpn(mode: String) {
        val pipe = instrumentation.uiAutomation.executeShellCommand("appops set ${context.packageName} ACTIVATE_VPN $mode")
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { check(it.readBytes().isEmpty()) { "Could not set VPN app op" } }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what: ${DataStore.serviceState}" }
            SystemClock.sleep(200)
        }
    }

    @Test
    fun fullLocalUdpDenialReachesEncryptedHistoryAndRevokingConsentClearsIt() {
        assumeTrue(Build.MODEL.startsWith("sdk_gphone") && Build.VERSION.SDK_INT >= 29)
        val store = DataStore.configurationStore
        assumeTrue(DataStore.selectedProxy == 0L && DnsSettings.mode == DnsMode.PROFILE && DnsSettings.secondary == null)
        assumeTrue(store.getString(FIREWALL_POLICY) == null && !FirewallHistory.enabled)
        val previous = DnsSettings.endpoint
        val mode = DataStore.serviceMode
        val ask = DataStore.askForBackgroundUse
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        vpn("allow")
        try {
            DataStore.askForBackgroundUse = false
            DataStore.serviceMode = Key.MODE_VPN
            DnsSettings.endpoint = DnsEndpoint("https://resolver.example/dns-query", "192.0.2.20")
            store.putString(FIREWALL_POLICY, FirewallPolicy(setOf(FirewallSwitch.UDP)).encode())
            runBlocking {
                FirewallHistory.setEnabled(true)
                store.awaitWrites()
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("service binding") { DataStore.serviceState == BaseService.State.Stopped }
                lateinit var service: INekoBoxService
                scenario.onActivity { service = checkNotNull(it.connection.service) }
                assertTrue(service.selectDnsMode(DnsMode.PROFILE.name, DnsMode.FULL_LOCAL.name, false))
                runBlocking { store.refreshSuspend() }
                scenario.onActivity { it.connectOrStop() }
                await("local tunnel") { DataStore.serviceState.connected }
                DatagramSocket().use { socket ->
                    socket.send(DatagramPacket(byteArrayOf(1), 1, InetAddress.getByName("192.0.2.44"), 5012))
                }
                await("blocked packet") {
                    runBlocking { FirewallHistory.entries(null)?.entries?.any { it.reason == "udp" && it.ip == "192.0.2.44" && it.port == 5012 } == true }
                }
                runBlocking {
                    FirewallHistory.setEnabled(false)
                    assertNull(FirewallHistory.entries(null))
                }
                assertTrue(DataStore.serviceState.connected)
                scenario.onActivity { it.connectOrStop() }
                await("stop") { DataStore.serviceState == BaseService.State.Stopped }
            }
        } finally {
            NekoBox.stopService()
            runBlocking {
                if (FirewallHistory.enabled) FirewallHistory.setEnabled(false)
                DnsSettings.selectMode(DnsMode.PROFILE, false)
                DnsSettings.endpoint = previous
                store.putString(FIREWALL_POLICY, null)
                DataStore.serviceMode = mode
                DataStore.askForBackgroundUse = ask
                store.awaitWrites()
            }
            vpn("default")
        }
    }
}
