package xyz.nekobyte.nekobox.database

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.fmt.tailscale.acquireTailscaleState

/** A Tailscale node is removed only as its card showed it, and never while a core holds it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileManagerTailscaleTest {
    private var groupId = 0L

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
    }

    private fun exists(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) } != null

    private fun remove(id: Long, identity: String, group: Long = groupId) = runBlocking(Dispatchers.IO) { ProfileManager.deleteTailscaleIfUnchanged(id, group, identity) }

    @Test
    fun aConfirmedRemovalDeletesOnlyTheNodeAsShownAndNotWhileItRuns() {
        val node = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, TailscaleBean().apply { initializeDefaultValues() }) }
        val shown = node.uuid
        assertTrue(shown.isNotBlank())
        // A core runs it, alone or as a chain's hop: it holds the node's lease, and nothing is deleted.
        acquireTailscaleState(listOf(node.id)).use {
            assertTrue(runCatching { remove(node.id, shown) }.exceptionOrNull() is LeaseBusyException)
        }
        assertTrue(exists(node.id))
        // Another identity under the id, as a restore leaves it: kept.
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.setTailscaleMarker(node.id, "restored") }
        assertFalse(remove(node.id, shown))
        assertTrue(exists(node.id))
        // In another group: kept.
        val other = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        assertFalse(remove(node.id, "restored", other))
        assertTrue(exists(node.id))
        // Another kind of profile under an id: kept.
        val socks = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = groupId).putBean(SOCKSBean().apply { initializeDefaultValues() })) }
        assertFalse(remove(socks, ""))
        assertTrue(exists(socks))
        // As shown: deleted.
        assertTrue(remove(node.id, "restored"))
        assertFalse(exists(node.id))
    }
}
