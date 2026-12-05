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
import xyz.nekobyte.nekobox.fmt.tailscale.resetTailscaleIdentity

/**
 * A Tailscale node is deleted or saved by its card or editor only as that node ([TailscaleTarget]: id, group, marker),
 * and never while a core holds it; other deletions behave as before.
 */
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

    private fun remove(target: TailscaleTarget) = runBlocking(Dispatchers.IO) { ProfileManager.deleteTailscaleNode(target) }

    private fun node() = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, TailscaleBean().apply { initializeDefaultValues() }) }

    private fun target(node: ProxyEntity) = TailscaleTarget(node.id, node.groupId, node.uuid)

    @Test
    fun aRemovalTakesOnlyTheNodeAsShownAndNotWhileItRuns() {
        val node = node()
        val shown = target(node)
        assertTrue(shown.marker.isNotBlank())
        // A core runs it, alone or as a chain's hop: it holds the node's lease, and nothing is deleted.
        acquireTailscaleState(listOf(node.id)).use {
            assertTrue(runCatching { remove(shown) }.exceptionOrNull() is LeaseBusyException)
        }
        assertTrue(exists(node.id))
        // Another node restored under the id (another marker): kept.
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.setTailscaleMarker(node.id, "restored") }
        assertFalse(remove(shown))
        assertTrue(exists(node.id))
        // The same node shown in another group: kept.
        val other = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        assertFalse(remove(shown.copy(groupId = other, marker = "restored")))
        assertTrue(exists(node.id))
        // A blank marker matches only a blank one: a marked node is not taken for a legacy one.
        assertFalse(remove(shown.copy(marker = "")))
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.setTailscaleMarker(node.id, "") }
        assertFalse(remove(shown.copy(marker = "restored")))
        assertTrue(exists(node.id))
        // A legacy node as shown: deleted.
        assertTrue(remove(shown.copy(marker = "")))
        assertFalse(exists(node.id))
    }

    // A restore put a SOCKS profile under the node's id while its removal was being confirmed: nothing is deleted.
    @Test
    fun aRemovalTakesNoOtherKindOfProfileUnderTheId() {
        val node = node()
        val shown = target(node)
        ConfigBuilderTestEnv.io {
            ProfileDatabase.proxyDao.deleteById(node.id)
            ProfileDatabase.proxyDao.addProxy(ProxyEntity(id = node.id, groupId = groupId).putBean(SOCKSBean().apply { initializeDefaultValues() }))
        }
        assertFalse(remove(shown))
        assertEquals(ProxyEntity.TYPE_SOCKS, ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(node.id)?.type })
    }

    // Home's row removal and the local API delete as they always did: a stopped Tailscale row goes.
    @Test
    fun anOrdinaryDeletionStillTakesAStoppedTailscaleRow() {
        val node = node()
        runBlocking(Dispatchers.IO) { ProfileManager.deleteProfile(node.groupId, node.id) }
        assertFalse(exists(node.id))
    }

    // An editor's Reset identity: only the node it loaded is reset (a replacement under the id is left as it is), and
    // the editor goes on with the new marker it gets back, so its Save still reaches the node.
    @Test
    fun aResetActsOnlyOnTheNodeAsLoadedAndHandsBackItsNewMarker() {
        val node = node()
        val loaded = target(node)
        fun reset(target: TailscaleTarget) = ConfigBuilderTestEnv.io { resetTailscaleIdentity(target.id, target) }
        fun marker() = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(node.id)!!.uuid }
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.setTailscaleMarker(node.id, "restored") }
        assertTrue(runCatching { reset(loaded) }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
        assertEquals("restored", marker())
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.setTailscaleMarker(node.id, loaded.marker) }
        val fresh = reset(loaded)
        assertEquals(fresh, marker())
        assertTrue(fresh != loaded.marker)
        fun save(target: TailscaleTarget) = ConfigBuilderTestEnv.io { ProfileManager.saveTailscaleNode(target, "", TailscaleBean().apply { initializeDefaultValues() }, false) }
        assertTrue(runCatching { save(loaded) }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
        save(loaded.copy(marker = fresh))
        // Another kind of profile under the id, or none: the same conflict, not an error of its own.
        ConfigBuilderTestEnv.io {
            ProfileDatabase.proxyDao.deleteById(node.id)
            ProfileDatabase.proxyDao.addProxy(ProxyEntity(id = node.id, groupId = groupId).putBean(SOCKSBean().apply { initializeDefaultValues() }))
        }
        assertTrue(runCatching { reset(loaded.copy(marker = fresh)) }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteById(node.id) }
        assertTrue(runCatching { reset(loaded.copy(marker = fresh)) }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
    }

    @Test
    fun anEditorSaveWritesOnlyTheNodeAsLoadedAndNotWhileItRuns() {
        val node = node()
        val loaded = target(node)
        fun save(target: TailscaleTarget = loaded) = ConfigBuilderTestEnv.io {
            ProfileManager.saveTailscaleNode(
                target,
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
        assertTrue(runCatching { save(loaded.copy(groupId = other)) }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
        assertTrue(runCatching { save(loaded.copy(marker = "restored")) }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
        assertEquals("", hostname())
        save()
        assertEquals("edited", hostname())
        // Another node restored under the id: the editor's save, holding what it loaded, refuses.
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.setTailscaleMarker(node.id, "restored") }
        assertTrue(runCatching { save() }.exceptionOrNull()?.message?.contains("tailscale:conflict") == true)
    }
}
