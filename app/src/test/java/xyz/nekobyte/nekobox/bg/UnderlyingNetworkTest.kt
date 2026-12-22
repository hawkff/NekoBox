package xyz.nekobyte.nekobox.bg

import android.app.Application
import android.net.LinkProperties
import android.net.Network
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.utils.DefaultNetworkListener

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [UnderlyingNetworkShadow::class])
class UnderlyingNetworkTest {
    private val logSink = Logs.sink
    private lateinit var service: VpnService

    @Before
    fun setUp() {
        Logs.sink = {}
        ConfigBuilderTestEnv.reset()
        DataStore.vpnService = null
        UnderlyingNetworkShadow.told.clear()
        service = Robolectric.buildService(VpnService::class.java).get()
    }

    @After
    fun tearDown() {
        DefaultNetworkListener.stop(service)
        DataStore.vpnService = null
        NekoBox.underlyingNetwork = null
        service.data.binder.close()
        Logs.sink = logSink
    }

    // Android reports every change of the signal while connected.
    @Test
    fun theVpnIsToldOfEachNetworkOnce_alsoOfOneThatCameBeforeIt() {
        runBlocking { service.preInit() }
        val manager = shadowOf(NekoBox.connectivity)
        val callback = manager.networkCallbacks.single()
        val (wifi, mobile) = listOf(41, 42).map { id -> ShadowNetwork.newInstance(id).also { manager.setLinkProperties(it, LinkProperties()) } }

        // Before the core starts there is nothing to tell: the next event does.
        callback.onAvailable(wifi)
        assertEquals(emptyList<Network>(), UnderlyingNetworkShadow.told)
        DataStore.vpnService = service
        repeat(3) { callback.onCapabilitiesChanged(wifi, ShadowNetworkCapabilities.newInstance()) }
        assertEquals(listOf(wifi), UnderlyingNetworkShadow.told)

        callback.onAvailable(mobile)
        callback.onLinkPropertiesChanged(mobile, LinkProperties())
        assertEquals(listOf(wifi, mobile), UnderlyingNetworkShadow.told)
    }
}

@Implements(android.net.VpnService::class)
class UnderlyingNetworkShadow {
    @Implementation
    fun setUnderlyingNetworks(networks: Array<Network>?): Boolean {
        told.addAll(networks.orEmpty())
        return true
    }

    companion object {
        val told = mutableListOf<Network>()
    }
}
