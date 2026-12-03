package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.ServiceStopGate
import xyz.nekobyte.nekobox.bg.vpnStoppedWithoutTunnel
import xyz.nekobyte.nekobox.database.DataStore
import java.io.IOException

/** How a Tailcat test's protect server decides, and the service state it trusts for that. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatTestProtectionTest {
    private val cachedState = DataStore.serviceState

    @After
    fun tearDown() {
        DataStore.serviceState = cachedState
    }

    @Test
    fun aSocketIsProtectedThroughTheServiceWheneverItCanBe() {
        val forwarded = mutableListOf<Int>()
        tailcatTestProtection(stopped = { error("not asked") }, forward = { forwarded += it })(7)
        assertEquals(listOf(7), forwarded)
    }

    @Test
    fun withoutTheServicesProtectServerOnlyAVpnStoppedForGoodLetsASocketGoUnprotected() {
        val refused = IOException("no protect server")
        tailcatTestProtection(stopped = { true }, forward = { throw refused })(7)
        // The state this process heard of last says stopped, or nothing yet: neither is the service's word.
        for (cached in listOf(BaseService.State.Stopped, BaseService.State.Idle)) {
            DataStore.serviceState = cached
            assertSame(refused, runCatching { tailcatTestProtection(stopped = { false }, forward = { throw refused })(7) }.exceptionOrNull())
        }
    }

    @Test
    fun theServiceIsStoppedForGoodOnlyWithoutAHeldTunnelOrARestartOnItsWay() {
        val gate = ServiceStopGate()
        assertTrue(vpnStoppedWithoutTunnel(BaseService.State.Stopped, false, gate))
        for (state in BaseService.State.values().filter { it != BaseService.State.Stopped }) {
            assertFalse(state.name, vpnStoppedWithoutTunnel(state, false, gate))
        }
        // A kill switch restart: the teardown keeps the tunnel, and the service is Stopped until the restart starts.
        gate.onStopRequested(restart = true, hold = true, alreadyStopping = false)
        assertFalse(vpnStoppedWithoutTunnel(BaseService.State.Stopped, true, gate))
        assertFalse(vpnStoppedWithoutTunnel(BaseService.State.Stopped, false, gate))
        // The tunnel released, the restart still on its way.
        gate.holdTun = false
        assertFalse(vpnStoppedWithoutTunnel(BaseService.State.Stopped, false, gate))
        // A failure that blocks: the tunnel kept with no restart asked.
        gate.onStopRequested(restart = false, hold = true, alreadyStopping = false)
        assertFalse(vpnStoppedWithoutTunnel(BaseService.State.Stopped, false, gate))
        // An explicit stop.
        gate.onStopRequested(restart = false, hold = false, alreadyStopping = false)
        assertTrue(vpnStoppedWithoutTunnel(BaseService.State.Stopped, false, gate))
    }
}
