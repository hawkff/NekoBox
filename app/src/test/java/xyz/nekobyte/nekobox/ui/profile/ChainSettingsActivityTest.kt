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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ui.ProfileSelectActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

/**
 * The chain editor's hops, a field of its draft: a fresh open is ready once its stored hops are read; a recreation keeps
 * them, a hop picked across it included; each open edits its own draft.
 */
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

    private fun chain(name: String, proxies: List<Long>) = add(
        ChainBean().apply {
            this.name = name
            this.proxies = proxies
            initializeDefaultValues()
        },
    )

    private fun stored(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) }!!.requireBean() as ChainBean

    private fun intent(id: Long) = Intent(RuntimeEnvironment.getApplication(), ChainSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, id)

    // A fresh open, shown with [hops] hops.
    private fun open(id: Long, hops: Int) = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent(id)).setup().also { opened ->
        await("the stored hops") { opened.get().ready && opened.get().hops().size == hops }
    }

    // Starts the picker and returns its request, to answer it later.
    private fun pick(activity: ChainSettingsActivity): Int {
        activity.selectProfileForAdd.launch(Intent(activity, ProfileSelectActivity::class.java))
        return shadowOf(activity).nextStartedActivityForResult.requestCode
    }

    private fun answer(activity: ChainSettingsActivity, request: Int, profile: Long) {
        activity.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, profile))
    }

    private fun save(activity: ChainSettingsActivity) {
        activity.save()
        await("the editor to close") { activity.isFinishing }
    }

    @Test
    fun aFreshOpenIsReadyOnceItsHopsAreRead() {
        val hops = listOf(socks("a"), socks("b"))
        val gate = CompletableDeferred<Unit>()
        ProfileEditorActivity.loadGate = { gate.await() }
        try {
            controller = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent(chain("Chain", hops))).setup()
            assertFalse(controller.get().ready)
        } finally {
            ProfileEditorActivity.loadGate = null
            gate.complete(Unit)
        }
        await("the stored hops") { controller.get().ready }
        assertEquals(hops, controller.get().hops())
    }

    @Test
    fun aReorderSurvivesRecreationAndIsSaved() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val chain = chain("Chain", hops)
        controller = open(chain, 3)
        controller.get().moveHop(0, 1)
        controller.recreate()
        await("the draft again") { controller.get().ready }
        assertEquals(listOf(hops[1], hops[0], hops[2]), controller.get().hops())
        save(controller.get())
        assertEquals(listOf(hops[1], hops[0], hops[2]), stored(chain).proxies)
    }

    // A hop whose profile was deleted is not shown, and Save drops it.
    @Test
    fun saveStoresTheHopsItShows() {
        val deleted = socks("gone")
        val hops = listOf(socks("a"), deleted, socks("b"))
        val chain = chain("Chain", hops)
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteById(deleted) }
        controller = open(chain, 2)
        save(controller.get())
        assertEquals(listOf(hops[0], hops[2]), stored(chain).proxies)
    }

    // The picker answers the recreated editor, before or after its draft shows; Save stores the hop.
    @Test
    fun aHopPickedAcrossARotationIsSaved() {
        val hops = listOf(socks("a"), socks("b"))
        val added = socks("c")
        val chain = chain("Chain", hops)
        controller = open(chain, 2)
        val request = pick(controller.get())
        controller.recreate()
        answer(controller.get(), request, added)
        await("the picked hop") { controller.get().hops() == hops + added }
        save(controller.get())
        assertEquals(hops + added, stored(chain).proxies)
    }

    // A hop picked into A, A closed without saving, B opened: neither chain changes, and B's draft is B's.
    @Test
    fun aDiscardedEditorChangesNeitherChain() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val added = socks("d")
        val first = chain("A", hops)
        val second = chain("B", listOf(hops[2]))
        val a = open(first, 3)
        answer(a.get(), pick(a.get()), added)
        assertEquals(4, a.get().hops().size)
        a.get().finish()
        a.pause().stop().destroy()
        controller = open(second, 1)
        assertEquals(listOf(hops[2]), controller.get().hops())
        save(controller.get())
        assertEquals(hops, stored(first).proxies)
        assertEquals(listOf(hops[2]), stored(second).proxies)
    }

    // Save right after the picker answers stores the picked hop, in a stored chain and as a new chain's first hop.
    @Test
    fun saveRightAfterAPickStoresTheHop() {
        val hops = listOf(socks("a"), socks("b"))
        val added = socks("c")
        val chain = chain("Chain", hops)
        val a = open(chain, 2)
        answer(a.get(), pick(a.get()), added)
        save(a.get())
        assertEquals(hops + added, stored(chain).proxies)
        a.pause().stop().destroy()

        val before = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_CHAIN) }.toSet()
        controller = Robolectric.buildActivity(ChainSettingsActivity::class.java, Intent(RuntimeEnvironment.getApplication(), ChainSettingsActivity::class.java)).setup()
        await("the new chain's form") { controller.get().ready }
        answer(controller.get(), pick(controller.get()), added)
        save(controller.get())
        val made = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_CHAIN) }.filter { it !in before }
        assertTrue(made.size == 1)
        assertEquals(listOf(added), stored(made.single()).proxies)
    }

    // A hop picked while the lookup of the hops' profiles is held back stays; the hop whose profile is gone leaves; Save
    // waits for the lookup.
    @Test
    fun aHopPickedDuringTheLookupStaysAndAGoneOneLeaves() {
        val deleted = socks("gone")
        val hops = listOf(socks("a"), deleted, socks("b"))
        val added = socks("c")
        val chain = chain("Chain", hops)
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteById(deleted) }
        val gate = CompletableDeferred<Unit>()
        ChainSettingsActivity.hopsGate = { gate.await() }
        try {
            controller = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent(chain)).setup()
            await("the draft") { controller.get().ready }
            answer(controller.get(), pick(controller.get()), added)
            controller.get().save()
            idle()
            // Held: neither the pick nor the save has acted yet.
            assertEquals(hops, controller.get().hops())
            assertFalse(controller.get().isFinishing)
        } finally {
            ChainSettingsActivity.hopsGate = null
            gate.complete(Unit)
        }
        await("the editor to close") { controller.get().isFinishing }
        assertEquals(listOf(hops[0], hops[2], added), stored(chain).proxies)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            idle()
            if (condition()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }
}
