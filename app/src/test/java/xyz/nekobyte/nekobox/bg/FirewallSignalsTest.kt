package xyz.nekobyte.nekobox.bg

import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FirewallSignalsTest {
    private lateinit var app: Application
    private val states = mutableListOf<Triple<String, Boolean, Set<Int>>>()
    private val windowEvents = mutableListOf<Boolean>()
    private val service: (Boolean) -> Unit = { windowEvents += it }
    private val sessions = mutableListOf<FirewallSignals>()

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
    }

    @After
    fun tearDown() {
        sessions.forEach { it.close() }
        FirewallSignals.detach(service)
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun session(background: Boolean): FirewallSignals {
        val signals = FirewallSignals(app, { network, locked, owners -> states += Triple(network, locked, owners) }, background)
        sessions += signals
        signals.start()
        return signals
    }

    private fun capabilities(vararg transports: Int) = ShadowNetworkCapabilities.newInstance().also { capabilities ->
        transports.forEach { shadowOf(capabilities).addTransportType(it) }
    }

    private fun broadcast(intent: Intent) {
        app.sendBroadcast(intent)
        idle()
    }

    @Test
    fun networkNamesComeFromTheUnderlyingTransportAndFailClosed() {
        assertEquals("wifi", FirewallSignals.networkName(capabilities(NetworkCapabilities.TRANSPORT_WIFI)))
        assertEquals("mobile", FirewallSignals.networkName(capabilities(NetworkCapabilities.TRANSPORT_CELLULAR)))
        assertEquals("other", FirewallSignals.networkName(capabilities(NetworkCapabilities.TRANSPORT_ETHERNET)))
        assertEquals("other", FirewallSignals.networkName(capabilities(NetworkCapabilities.TRANSPORT_BLUETOOTH)))
        // Android's fallback can hand over the VPN itself, which carries its underlying transports.
        assertEquals("wifi", FirewallSignals.networkName(capabilities(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI)))
        assertEquals("other", FirewallSignals.networkName(capabilities(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_ETHERNET)))
        assertEquals("unknown", FirewallSignals.networkName(capabilities(NetworkCapabilities.TRANSPORT_VPN)))
        assertEquals("unknown", FirewallSignals.networkName(null))
    }

    @Test
    fun accessibilityEnabledMatchesOnlyThisService() {
        val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        val own = ComponentName(app, FirewallAccessibilityService::class.java)
        assertFalse(FirewallSignals.accessibilityEnabled(app))
        Settings.Secure.putString(app.contentResolver, key, "other.app/other.app.Reader")
        assertFalse(FirewallSignals.accessibilityEnabled(app))
        Settings.Secure.putString(app.contentResolver, key, "other.app/other.app.Reader:${own.flattenToShortString()}")
        assertTrue(FirewallSignals.accessibilityEnabled(app))
    }

    @Test
    fun theUnderlyingNetworkIsReportedOnChangeOnly() {
        session(background = false)
        assertEquals(Triple("unknown", false, emptySet<Int>()), states.last())
        val manager = shadowOf(NekoBox.connectivity)
        val callback = manager.networkCallbacks.single()
        val wifi = ShadowNetwork.newInstance(41).also { manager.setNetworkCapabilities(it, capabilities(NetworkCapabilities.TRANSPORT_WIFI)) }

        callback.onAvailable(wifi)
        assertEquals(Triple("wifi", false, emptySet<Int>()), states.last())
        val reported = states.size
        callback.onCapabilitiesChanged(wifi, capabilities(NetworkCapabilities.TRANSPORT_WIFI))
        assertEquals(reported, states.size)

        callback.onLost(wifi)
        assertEquals(Triple("unknown", false, emptySet<Int>()), states.last())

        sessions.single().close()
        assertTrue(manager.networkCallbacks.isEmpty())
    }

    @Test
    fun lockFollowsTheScreenAndKeyguardUntilClose() {
        session(background = false)
        assertEquals(Triple("unknown", false, emptySet<Int>()), states.last())

        broadcast(Intent(Intent.ACTION_SCREEN_OFF))
        assertEquals(Triple("unknown", true, emptySet<Int>()), states.last())
        // The screen came on at the lock screen.
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        val reported = states.size
        broadcast(Intent(Intent.ACTION_SCREEN_ON))
        assertEquals(reported, states.size)

        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        broadcast(Intent(Intent.ACTION_USER_PRESENT))
        assertEquals(Triple("unknown", false, emptySet<Int>()), states.last())

        sessions.single().close()
        val closed = states.size
        broadcast(Intent(Intent.ACTION_SCREEN_OFF))
        assertEquals(closed, states.size)
    }

    @Test
    fun multipleOwnersStayAllowedUntilTheirLastWindowCloses() {
        FirewallSignals.attach(service)
        assertEquals(listOf(false), windowEvents)
        session(background = true)
        assertEquals(listOf(false, true), windowEvents)
        assertTrue(states.last().third.isEmpty())
        FirewallSignals.onWindows(service, setOf(10060, 10061))
        assertEquals(setOf(10060, 10061), states.last().third)
        val reported = states.size
        FirewallSignals.onWindows(service, setOf(10061, 10060))
        assertEquals(reported, states.size)
        FirewallSignals.onWindows(service, setOf(10061))
        assertEquals(setOf(10061), states.last().third)
        FirewallSignals.onWindows(service, emptySet())
        assertTrue(states.last().third.isEmpty())
    }

    @Test
    fun removalAndLockRevokeOwnersWithoutWaitingForAWindowEvent() {
        FirewallSignals.attach(service)
        session(background = true)
        FirewallSignals.onWindows(service, setOf(10060, 10061))
        broadcast(Intent(Intent.ACTION_PACKAGE_REMOVED, Uri.parse("package:reader.app")).putExtra(Intent.EXTRA_UID, 10060))
        assertEquals(setOf(10061), states.last().third)
        broadcast(Intent(Intent.ACTION_SCREEN_OFF))
        FirewallSignals.onWindows(service, setOf(10060))
        assertTrue(states.last().third.isEmpty())
        assertFalse(windowEvents.last())
        assertTrue(FirewallSignals.pausedForLock())
        broadcast(Intent(Intent.ACTION_USER_PRESENT))
        assertFalse(FirewallSignals.pausedForLock())
        assertTrue(windowEvents.last())
        assertTrue(states.last().third.isEmpty())
        broadcast(Intent(Intent.ACTION_SCREEN_OFF))
        sessions.single().close()
        assertFalse(FirewallSignals.pausedForLock())
    }

    @Test
    fun offSessionsAndLostPermissionNeverGrant() {
        FirewallSignals.attach(service)
        session(background = false)
        assertEquals(listOf(false), windowEvents)
        FirewallSignals.onWindows(service, setOf(10060))
        assertTrue(states.all { it.third.isEmpty() })
        sessions.single().close()

        val older = session(background = true)
        FirewallSignals.onWindows(service, setOf(10060))
        assertEquals(setOf(10060), states.last().third)
        session(background = true)
        older.close()
        assertTrue(windowEvents.last())
        FirewallSignals.onWindows(service, setOf(10060, 10061))
        assertEquals(setOf(10060, 10061), states.last().third)
        FirewallSignals.detach(service)
        FirewallSignals.onWindows(service, setOf(10061))
        assertTrue(states.last().third.isEmpty())
    }
}
