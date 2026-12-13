package xyz.nekobyte.nekobox.bg

import android.app.Application
import android.content.ComponentName
import android.content.Intent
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
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.BootReceiver
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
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
    fun dnsOnlyConsentCannotOverrideUnknownOrActiveLockdown() {
        assertFalse(dnsOnlyAllowed(null, killSwitch = false, consent = true))
        assertFalse(dnsOnlyAllowed(true, killSwitch = true, consent = true))
        assertFalse(dnsOnlyAllowed(false, killSwitch = true, consent = false))
        assertTrue(dnsOnlyAllowed(false, killSwitch = true, consent = true))
        assertTrue(dnsOnlyAllowed(false, killSwitch = false, consent = false))
    }
}
