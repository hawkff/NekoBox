package xyz.nekobyte.nekobox.bg

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.NetworkCapabilities
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.BootReceiver
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DataStore.serviceMode = Key.MODE_VPN
        DataStore.selectedProxy = 47L
        DnsSettings.endpoint = DnsEndpoint("https://dns.quad9.net/dns-query", "9.9.9.9")
        DataStore.configurationStore.putString(DnsSettings.MODE, DnsMode.FULL_LOCAL.name)
    }

    @Test
    fun noIdOrProfileEntryPointCanPromoteAStartToLocal() {
        for (id in listOf(-1L, 0L, 47L)) {
            val intent = Intent().putExtra(Action.EXTRA_PROFILE_ID, id)
            assertEquals(DnsMode.PROFILE, intent.requestedDnsMode())
            assertNull(intent.putExtra(EXTRA_DNS_MODE, DnsMode.FULL_LOCAL.name).requestedDnsMode())
            NekoBox.startService(id)
        }
        NekoBox.startService(byUser = false)
        NekoBox.startLocalService(DnsMode.DNS_ONLY)
        DataStore.configurationStore.putBoolean(Key.PERSIST_ACROSS_REBOOT, true)
        BootReceiver.restore(app)
        assertNull(shadowOf(app).nextStartedService)
        NekoBox.startLocalService(DnsMode.FULL_LOCAL)
        val start = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(VpnService::class.java.name, start.component?.className)
        assertEquals(DnsMode.FULL_LOCAL, start.requestedDnsMode())
        assertFalse(start.getBooleanExtra(Action.EXTRA_AUTOMATED, true))
        assertFalse(start.hasExtra(Action.EXTRA_PROFILE_ID))
        assertEquals(47L, DataStore.selectedProxy)
    }

    @Test
    fun serviceRejectsStaleWrongServiceOrUnattendedRequestsBeforePermission() {
        val controller = Robolectric.buildService(VpnService::class.java).create()
        val service = controller.get()
        try {
            val start = Intent().putExtra(EXTRA_DNS_MODE, DnsMode.FULL_LOCAL.name)
            assertTrue(service.refusesStart(null))
            assertTrue(service.refusesStart(Intent(android.net.VpnService.SERVICE_INTERFACE)))
            assertTrue(service.refusesStart(start))
            assertTrue(service.refusesStart(start.putExtra(Action.EXTRA_AUTOMATED, true)))
            assertFalse(service.refusesStart(start.putExtra(Action.EXTRA_AUTOMATED, false)))
            DataStore.serviceMode = Key.MODE_PROXY
            assertTrue(service.refusesStart(start))
            DataStore.serviceMode = Key.MODE_VPN
            DnsSettings.endpoint = null
            assertTrue(service.refusesStart(start))
            DataStore.configurationStore.putString(DnsSettings.MODE, DnsMode.PROFILE.name)
            assertTrue(service.refusesStart(start))
            assertEquals(BaseService.State.Stopped, service.data.state)
            assertEquals(47L, DataStore.selectedProxy)
            assertNull(service.conn)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun onlyThePendingRestartCanResumeALocalSession() {
        val controller = Robolectric.buildService(VpnService::class.java).create()
        val service = controller.get()
        val data = service.data
        try {
            data.dns.mode = DnsMode.FULL_LOCAL
            data.restarting = true
            val restart = Intent().putExtra(EXTRA_DNS_MODE, DnsMode.FULL_LOCAL.name)
                .putExtra(EXTRA_DNS_RESTART, data.stopGate.captureGeneration())
            assertFalse(service.refusesStart(restart))
            data.stopGate.onEnterStopState()
            assertTrue(service.refusesStart(restart))
            assertTrue(service.refusesStart(Intent()))
            data.restarting = false
            assertTrue(service.refusesStart(restart))
        } finally {
            data.restarting = false
            controller.destroy()
        }
    }

    @Test
    fun localReceiverIgnoresProfileReloadAndAutomatedStop() {
        val controller = Robolectric.buildService(VpnService::class.java).create()
        val service = controller.get()
        val data = service.data
        try {
            data.dns.mode = DnsMode.FULL_LOCAL
            data.state = BaseService.State.Connected
            data.receiver.onReceive(app, Intent(Action.RELOAD).putExtra(Action.EXTRA_PROFILE_ID, 0L))
            data.receiver.onReceive(app, Intent(Action.TAILCAT_CHANGED))
            data.receiver.onReceive(app, Intent(Action.CLOSE).putExtra(Action.EXTRA_AUTOMATED, true))
            assertEquals(BaseService.State.Connected, data.state)
            assertEquals(47L, DataStore.selectedProxy)
            assertEquals(-1L, data.binder.runningProfileId)
            assertNull(data.binder.localProxy)
            assertEquals(DnsMode.FULL_LOCAL.localTitle(), data.binder.profileName)
        } finally {
            data.state = BaseService.State.Stopped
            controller.destroy()
        }
    }

    @Test
    fun aColdWidgetStartUsesTheSavedModeNotAnUnboundScreensLastState() {
        DataStore.configurationStore.putString(DnsSettings.MODE, DnsMode.PROFILE.name)
        DnsSettings.protectingLocally = true
        try {
            NekoBox.startService(47L, byUser = false)
            val request = checkNotNull(shadowOf(app).nextStartedService)
            assertEquals(47L, request.getLongExtra(Action.EXTRA_PROFILE_ID, -1))
            assertEquals(DnsMode.PROFILE, request.requestedDnsMode())
        } finally {
            DnsSettings.protectingLocally = false
        }
    }

    @Test
    fun aNewPickReplacesTheTargetUntilTheResumedStartTakesIt() {
        val controller = Robolectric.buildService(VpnService::class.java).create()
        val data = controller.get().data
        try {
            data.dns.mode = DnsMode.FULL_LOCAL
            data.state = BaseService.State.Stopping
            data.resumeTarget = 1L
            data.stopGate.onStopRequested(restart = true, hold = true, alreadyStopping = false)
            DnsSettings.protectingLocally = true
            data.receiver.onReceive(app, Intent(ACTION_STOP_PROTECTION))
            assertTrue(data.stopGate.pendingRestart)
            assertTrue(data.stopGate.holdTun)
            fun pick(id: Long) = data.receiver.onReceive(app, Intent(ACTION_RESUME_PROFILE).putExtra(Action.EXTRA_PROFILE_ID, id))
            pick(2L)
            assertEquals(2L, data.resumeTarget)
            data.dns.mode = DnsMode.PROFILE
            data.state = BaseService.State.Stopped
            data.restarting = true
            pick(3L)
            assertEquals(3L, data.resumeTarget)
            data.stopGate.onStopRequested(restart = false, hold = false, alreadyStopping = true)
            pick(4L)
            assertEquals(3L, data.resumeTarget)
        } finally {
            DnsSettings.protectingLocally = false
            data.restarting = false
            controller.destroy()
        }
    }

    @Test
    fun automaticProtectionRequiresAProfileVpnAndAnEncryptedResolver() = runBlocking {
        assertTrue(runCatching { DnsSettings.setKeepProtection(true) }.isFailure)
        DnsSettings.selectMode(DnsMode.PROFILE, false)
        DataStore.serviceMode = Key.MODE_PROXY
        assertTrue(runCatching { DnsSettings.setKeepProtection(true) }.isFailure)
        DataStore.serviceMode = Key.MODE_VPN
        DnsSettings.endpoint = null
        assertTrue(runCatching { DnsSettings.setKeepProtection(true) }.isFailure)
        assertFalse(DnsSettings.keepProtection)
    }

    @Test
    fun automaticProtectionDoesNotChangeTheSavedModeOrPermitColdLocalStarts() {
        DataStore.configurationStore.putString(DnsSettings.MODE, DnsMode.PROFILE.name)
        assertFalse(DnsSettings.keepProtection)
        assertTrue(DnsSettings.KEEP_PROTECTION in DnsSettings.deviceOnly)
        runBlocking { DnsSettings.setKeepProtection(true) }
        val controller = Robolectric.buildService(VpnService::class.java).create()
        val service = controller.get()
        try {
            val localStart = Intent().putExtra(EXTRA_DNS_MODE, DnsMode.FULL_LOCAL.name).putExtra(Action.EXTRA_AUTOMATED, false)
            assertTrue(service.refusesStart(localStart))
            assertTrue(service.refusesStart(Intent(ACTION_RESUME_PROFILE)))
            assertFalse(service.refusesStart(Intent()))

            service.data.dns.mode = DnsMode.FULL_LOCAL
            service.data.restarting = true
            DnsSettings.protectingLocally = true
            val restart = Intent(localStart).putExtra(EXTRA_DNS_RESTART, service.data.stopGate.captureGeneration())
            assertFalse(service.refusesStart(restart))
            assertTrue(service.refusesStart(localStart))
            assertTrue(service.refusesStart(Intent()))
            assertEquals(DnsMode.FULL_LOCAL, DnsSettings.mode)
            assertEquals(DnsMode.PROFILE, DnsSettings.selectedMode)
            assertFalse(DnsSettings.enabled)
            assertTrue(service.data.binder.localProtection)
            NekoBox.startLocalService(DnsMode.FULL_LOCAL)
            assertNull(shadowOf(app).nextStartedService)
            NekoBox.toggleService()
            assertEquals(ACTION_RESUME_PROFILE, shadowOf(app).broadcastIntents.last().action)
            NekoBox.stopService()
            assertEquals(Action.CLOSE, shadowOf(app).broadcastIntents.last().action)
        } finally {
            service.data.restarting = false
            DnsSettings.protectingLocally = false
            controller.destroy()
        }
        assertEquals(DnsMode.PROFILE, DnsSettings.mode)
        NekoBox.toggleService()
        assertEquals(ACTION_DISCONNECT_SERVER, shadowOf(app).broadcastIntents.last().action)
    }

    @Test
    fun resumeRetriesKeepTheExplicitPickUntilAnotherPickOrAnExplicitStop() {
        val controller = Robolectric.buildService(VpnService::class.java).create()
        val data = controller.get().data
        try {
            data.restarting = true
            data.resumeTarget = 52L
            data.finishVpnStop(DnsMode.PROFILE)
            assertEquals(52L, data.takeResumeTarget())
            assertNull(data.resumeTarget)
            // A timeout with the tunnel held retries without a new intent or saved selection.
            data.finishVpnStop(null)
            assertEquals(52L, data.takeResumeTarget())
            assertEquals(47L, DataStore.selectedProxy)
            data.retargetResume(53L)
            data.finishVpnStop(null)
            assertEquals(53L, data.takeResumeTarget())
            data.retargetResume(0L)
            assertEquals(0L, data.takeResumeTarget())
            data.restarting = false
            data.finishVpnStop(null)
            assertNull(data.takeResumeTarget())
            assertEquals(47L, DataStore.selectedProxy)
        } finally {
            data.restarting = false
            controller.destroy()
        }
    }

    @Test
    fun aLateLocalStopCannotDisconnectAResumedServerOrAManualTunnel() {
        val controller = Robolectric.buildService(VpnService::class.java).create()
        val data = controller.get().data
        try {
            NekoBox.stopLocalProtection()
            val stop = shadowOf(app).broadcastIntents.last()
            assertEquals(ACTION_STOP_PROTECTION, stop.action)
            data.state = BaseService.State.Connected
            for (mode in DnsMode.entries) {
                data.dns.mode = mode
                data.receiver.onReceive(app, stop)
                assertEquals(BaseService.State.Connected, data.state)
            }
        } finally {
            data.state = BaseService.State.Stopped
            controller.destroy()
        }
    }

    @Test
    fun blockedLocalTunnelDoesNotAdvertiseDirectTraffic() {
        assertEquals(app.getString(R.string.dns_protection_blocking), DnsMode.FULL_LOCAL.blockingTitle())
    }

    @Test
    fun localTunnelUsesDeliveredCapabilitiesAndRejectsVpnNetworks() {
        val controller = Robolectric.buildService(VpnService::class.java).create()
        val service = controller.get()
        val network = ShadowNetwork.newInstance(41)
        val physical = ShadowNetworkCapabilities.newInstance()
        shadowOf(physical).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        val vpn = ShadowNetworkCapabilities.newInstance()
        shadowOf(vpn).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        try {
            shadowOf(NekoBox.connectivity).setNetworkCapabilities(network, physical)
            service.updateLocalNetwork(network, null)
            assertEquals(network, service.localNetwork)
            service.updateLocalNetwork(network, vpn)
            assertNull(service.localNetwork)
            service.updateLocalNetwork(network, physical)
            assertEquals(network, service.localNetwork)
            service.updateLocalNetwork(null, null)
            assertNull(service.localNetwork)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun dnsOnlyConsentCannotOverrideUnknownOrActiveLockdown() {
        assertFalse(dnsOnlyAllowed(null, killSwitch = false, consent = true))
        assertFalse(dnsOnlyAllowed(true, killSwitch = true, consent = true))
        assertFalse(dnsOnlyAllowed(false, killSwitch = true, consent = false))
        assertTrue(dnsOnlyAllowed(false, killSwitch = true, consent = true))
        assertTrue(dnsOnlyAllowed(false, killSwitch = false, consent = false))
    }
}
