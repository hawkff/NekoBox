package xyz.nekobyte.nekobox.ui.profile

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.fakes.RoboMenuItem
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ui.ProfileSelectActivity

/** The chain editor's hops live in the draft store: a recreated editor keeps a reorder, and Save stores it, loaded or not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChainSettingsActivityTest {
    private var groupId = 0L
    private lateinit var controller: ActivityController<ChainSettingsActivity>

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    private fun add(bean: AbstractBean) = ConfigBuilderTestEnv.io {
        ProxyEntity(groupId = groupId).apply {
            putBean(bean)
            id = ProfileDatabase.proxyDao.addProxy(this)
        }.id
    }

    private fun socks(name: String) = add(
        SOCKSBean().apply {
            this.name = name
            serverAddress = "192.0.2.1"
            serverPort = 1080
            initializeDefaultValues()
        },
    )

    @Test
    fun aReorderSurvivesRecreationAndIsSaved() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val chain = add(
            ChainBean().apply {
                name = "Chain"
                proxies = hops
                initializeDefaultValues()
            },
        )
        val intent = Intent(RuntimeEnvironment.getApplication(), ChainSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, chain)
        controller = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent).setup()
        await("the hops") { controller.get().proxyList.size == 3 }
        // Positions count the Add row first.
        controller.get().configurationAdapter.move(1, 2)
        assertEquals(listOf(hops[1], hops[0], hops[2]), controller.get().proxyList.map { it.id })

        controller.recreate()
        await("the hops again") { controller.get().proxyList.size == 3 }
        assertEquals(listOf(hops[1], hops[0], hops[2]), controller.get().proxyList.map { it.id })
        assertEquals(true, DataStore.dirty)

        // Save before the recreated list has loaded: it stores the hops of the draft, not the empty list on screen.
        with(controller.get()) {
            proxyList.clear()
            assertEquals(listOf(hops[1], hops[0], hops[2]), ChainBean().apply { serialize() }.proxies)
        }
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the chain to be stored") {
            (ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(chain) }!!.requireBean() as ChainBean).proxies == listOf(hops[1], hops[0], hops[2])
        }
    }

    // A hop picked while the stored hops are still loading joins them once they are on screen; Save stores all.
    @Test
    fun aHopAddedWhileTheHopsLoadJoinsThem() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val added = socks("d")
        val chain = add(
            ChainBean().apply {
                name = "Chain"
                proxies = hops
                initializeDefaultValues()
            },
        )
        val intent = Intent(RuntimeEnvironment.getApplication(), ChainSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, chain)
        controller = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent).setup()
        val activity = controller.get()
        // The picker answers before the main thread has run the load's result.
        activity.selectProfileForAdd.launch(Intent(activity, ProfileSelectActivity::class.java))
        val picker = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(picker.intent, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, added))
        await("the hops and the new one") { activity.proxyList.size == 4 }
        assertEquals(hops + added, activity.proxyList.map { it.id })
        activity.onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the chain to be stored") {
            (ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(chain) }!!.requireBean() as ChainBean).proxies == hops + added
        }
    }

    // Apply while a picked hop waits for the held load: Save waits for the hop, and the stored chain has them all.
    @Test
    fun applyWhileAPickedHopWaitsStoresItToo() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val added = socks("d")
        val chain = add(
            ChainBean().apply {
                name = "Chain"
                proxies = hops
                initializeDefaultValues()
            },
        )
        val gate = CompletableDeferred<Unit>()
        ChainSettingsActivity.loadGate = { gate.await() }
        try {
            val intent = Intent(RuntimeEnvironment.getApplication(), ChainSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, chain)
            controller = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent).setup()
            val activity = controller.get()
            activity.selectProfileForAdd.launch(Intent(activity, ProfileSelectActivity::class.java))
            val picker = shadowOf(activity).nextStartedActivityForResult
            shadowOf(activity).receiveResult(picker.intent, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, added))
            activity.onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
            // Held: nothing is stored yet, the old hops alone least of all.
            repeat(20) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertFalse(activity.isFinishing)
            assertEquals(hops, (ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(chain) }!!.requireBean() as ChainBean).proxies)
            gate.complete(Unit)
            await("the chain to be stored with the picked hop") {
                (ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(chain) }!!.requireBean() as ChainBean).proxies == hops + added
            }
        } finally {
            ChainSettingsActivity.loadGate = null
        }
    }

    // Apply waits for a picked hop; the editor is then closed without saving and another chain's editor opens. Once the
    // load is released, neither the waiting hop nor the waiting Save writes anything: both chains stay as stored.
    @Test
    fun aClosedEditorsWaitingSaveAndHopWriteNothing() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val added = socks("d")
        fun chain(name: String, proxies: List<Long>) = add(
            ChainBean().apply {
                this.name = name
                this.proxies = proxies
                initializeDefaultValues()
            },
        )
        val first = chain("A", hops)
        val second = chain("B", listOf(hops[2]))
        fun stored(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean() as ChainBean
        fun open(id: Long) = Robolectric.buildActivity(
            ChainSettingsActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(), ChainSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id),
        ).setup()
        val gate = CompletableDeferred<Unit>()
        ChainSettingsActivity.loadGate = { gate.await() }
        try {
            val a = open(first)
            val activity = a.get()
            activity.selectProfileForAdd.launch(Intent(activity, ProfileSelectActivity::class.java))
            val picker = shadowOf(activity).nextStartedActivityForResult
            shadowOf(activity).receiveResult(picker.intent, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, added))
            activity.onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
            // Close -> No: the editor goes without saving.
            activity.finish()
            a.pause().stop().destroy()
            controller = open(second)
            await("B's draft") { DataStore.editingId == second }
            gate.complete(Unit)
            await("B's hops") { controller.get().proxyList.size == 1 }
            repeat(50) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals("A", stored(first).name)
            assertEquals(hops, stored(first).proxies)
            assertEquals("B", stored(second).name)
            assertEquals(listOf(hops[2]), stored(second).proxies)
            // B's draft has B's hops alone.
            assertEquals(hops[2].toString(), DataStore.serverProtocol)
        } finally {
            ChainSettingsActivity.loadGate = null
        }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }
}
