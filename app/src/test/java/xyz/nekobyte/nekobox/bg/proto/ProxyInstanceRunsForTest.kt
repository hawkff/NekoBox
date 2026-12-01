package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.ServiceStopGate
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean

/** A Tailcat rebuild that a core's package watcher asks for reaches the service only while that core still runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProxyInstanceRunsForTest {
    @Before
    fun setUp() = ConfigBuilderTestEnv.reset()

    private fun core() = ProxyInstance(ProxyEntity().putBean(SOCKSBean().apply { initializeDefaultValues() }))

    @Test
    fun aStopBetweenTheWatchersCheckAndTheServicesDecisionKeepsTheVpnStopped() {
        val core = core()
        val gate = ServiceStopGate()
        val generation = gate.captureGeneration()
        assertTrue(core.runsFor(core, gate, generation))
        // The watcher found a moved grant; before its decision runs on the main thread the user stops the VPN.
        gate.onEnterStopState()
        assertFalse(core.runsFor(core, gate, generation))
        assertFalse(core.runsFor(null, gate, generation))
    }

    @Test
    fun anotherCoreOfTheServiceIsNotRestartedForAnOldOnesWatcher() {
        val old = core()
        val gate = ServiceStopGate()
        val generation = gate.captureGeneration()
        // A restart took the old core's place: its stop moved the generation, and the service runs another core.
        assertFalse(old.runsFor(core(), gate, generation))
        gate.onEnterStopState()
        assertFalse(old.runsFor(core(), gate, gate.captureGeneration()))
    }
}
