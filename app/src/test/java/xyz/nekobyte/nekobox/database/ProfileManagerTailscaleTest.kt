package xyz.nekobyte.nekobox.database

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

/** A Tailscale node is deleted or saved only as it was shown, and never while a core holds it. */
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

    private fun remove(id: Long, identity: String = "", group: Long = groupId) = runBlocking(Dispatchers.IO) { ProfileManager.deleteProfile(group, id, identity) }

    private fun node() = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, TailscaleBean().apply { initializeDefaultValues() }) }

    @Test
    fun aDeletionTakesTheNodeOnlyAsShownAndNotWhileItRuns() {
        val node = node()
        val shown = node.uuid
        assertTrue(shown.isNotBlank())
        // A core runs it, alone or as a chain's hop: it holds the node's lease, and nothing is deleted.
        acquireTailscaleState(listOf(node.id)).use {
            assertTrue(runCatching { remove(node.id, shown) }.exceptionOrNull() is LeaseBusyException)
        }
        assertTrue(exists(node.id))
        // Shown as another kind of profile (no identity), as a restore can swap the row: kept.
        assertFalse(remove(node.id))
        assertTrue(exists(node.id))
        // Another identity under the id, as a restore leaves it: kept.
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.setTailscaleMarker(node.id, "restored") }
        assertFalse(remove(node.id, shown))
        assertTrue(exists(node.id))
        // In another group: kept.
        val other = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        assertFalse(remove(node.id, "restored", other))
        assertTrue(exists(node.id))
        // As shown: deleted.
        assertTrue(remove(node.id, "restored"))
        assertFalse(exists(node.id))
        // Other profiles go as before.
        val socks = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = groupId).putBean(SOCKSBean().apply { initializeDefaultValues() })) }
        assertTrue(remove(socks))
        assertFalse(exists(socks))
    }

    @Test
    fun anEditorSaveWritesTheNodeOnlyAsShownAndNotWhileItRuns() {
        val node = node()
        fun save(group: Long = groupId, identity: String = node.uuid) = ConfigBuilderTestEnv.io {
            ProfileManager.saveTailscaleNode(
                node.id,
                group,
                identity,
                "",
                TailscaleBean().apply {
                    initializeDefaultValues()
                    hostname = "edited"
                },
                false,
            )
        }
        fun hostname() = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(node.id)!!.tailscaleBean!!.hostname }
        acquireTailscaleState(listOf(node.id)).use {
            assertTrue(runCatching { save() }.exceptionOrNull() is LeaseBusyException)
        }
        val other = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        assertTrue(runCatching { save(group = other) }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
        assertTrue(runCatching { save(identity = "restored") }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
        assertEquals("", hostname())
        save()
        assertEquals("edited", hostname())
    }
}
