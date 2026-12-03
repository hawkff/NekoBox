package xyz.nekobyte.nekobox.ui.profile

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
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
import org.robolectric.fakes.RoboMenu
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

/**
 * The chain editor's hops: the draft store is their one source while the editor is open. A fresh open is ready once its
 * stored hops are shown; a recreation shows the draft at once; a picked hop goes into the draft at once, and only into
 * the draft of the editor that picked it.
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

    private fun intent(id: Long) = Intent(RuntimeEnvironment.getApplication(), ChainSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id)

    // A fresh open, shown.
    private fun open(id: Long, hops: Int) = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent(id)).setup().also { opened ->
        await("the stored hops") { opened.get().proxyList.size == hops }
    }

    // Starts the picker and returns its request, to answer it later.
    private fun pick(activity: ChainSettingsActivity): Int {
        activity.selectProfileForAdd.launch(Intent(activity, ProfileSelectActivity::class.java))
        return shadowOf(activity).nextStartedActivityForResult.requestCode
    }

    // The picker's answer, which goes into the draft before it returns.
    private fun answer(activity: ChainSettingsActivity, request: Int, profile: Long) {
        activity.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, profile))
    }

    private fun applyEnabled(activity: ChainSettingsActivity) = RoboMenu(activity).also { activity.onCreateOptionsMenu(it) }.findItem(R.id.action_apply).isEnabled

    @Test
    fun aFreshOpenIsReadyOnceItsHopsAreShown() {
        val hops = listOf(socks("a"), socks("b"))
        val opening = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent(chain("Chain", hops))).create()
        // Nothing has run on the main thread since: the stored hops are not shown yet.
        assertTrue(opening.get().proxyList.isEmpty())
        assertFalse(applyEnabled(opening.get()))
        controller = opening.start().resume().visible()
        await("the stored hops") { controller.get().proxyList.size == 2 }
        assertTrue(applyEnabled(controller.get()))
    }

    @Test
    fun aReorderSurvivesRecreationAndIsSaved() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val chain = chain("Chain", hops)
        controller = open(chain, 3)
        // Positions count the Add row first.
        controller.get().configurationAdapter.move(1, 2)
        controller.recreate()
        // Shown from the draft at once, with nothing read again.
        assertEquals(listOf(hops[1], hops[0], hops[2]), controller.get().proxyList.map { it.id })
        assertTrue(DataStore.dirty)
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the chain to be stored") { stored(chain).proxies == listOf(hops[1], hops[0], hops[2]) }
    }

    // A hop whose profile was deleted is not shown, and Apply drops it.
    @Test
    fun applyStoresTheHopsItShows() {
        val deleted = socks("gone")
        val hops = listOf(socks("a"), deleted, socks("b"))
        val chain = chain("Chain", hops)
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteById(deleted) }
        controller = open(chain, 2)
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the chain to be stored") { stored(chain).proxies == listOf(hops[0], hops[2]) }
    }

    // Every hop's profile was deleted: none is shown, and Apply stores the empty list it shows.
    @Test
    fun applyStoresNoHopsWhenEveryHopWasDeleted() {
        val hops = listOf(socks("a"), socks("b"))
        val chain = chain("Chain", hops)
        ConfigBuilderTestEnv.io { hops.forEach { ProfileDatabase.proxyDao.deleteById(it) } }
        controller = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent(chain)).setup()
        await("the form") { applyEnabled(controller.get()) }
        assertTrue(controller.get().proxyList.isEmpty())
        assertEquals("", DataStore.serverProtocol)
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the chain to be stored") { stored(chain).proxies.isNullOrEmpty() }
    }

    // The picker answers the recreated editor; Apply stores the hop.
    @Test
    fun aHopPickedAcrossARotationIsSaved() {
        val hops = listOf(socks("a"), socks("b"))
        val added = socks("c")
        val chain = chain("Chain", hops)
        controller = open(chain, 2)
        val request = pick(controller.get())
        controller.recreate()
        answer(controller.get(), request, added)
        assertEquals(hops + added, controller.get().proxyList.map { it.id })
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the chain to be stored") { stored(chain).proxies == hops + added }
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
        assertEquals(4, a.get().proxyList.size)
        a.get().finish()
        a.pause().stop().destroy()
        controller = open(second, 1)
        assertEquals(hops[2].toString(), DataStore.serverProtocol)
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("B's editor to close") { controller.get().isFinishing }
        assertEquals("A", stored(first).name)
        assertEquals(hops, stored(first).proxies)
        assertEquals("B", stored(second).name)
        assertEquals(listOf(hops[2]), stored(second).proxies)
    }

    // A's picker answers after B's editor took the draft: the hop goes nowhere.
    @Test
    fun aPickForAnEditorWhoseDraftWasTakenIsIgnored() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val added = socks("d")
        val first = chain("A", hops)
        val second = chain("B", listOf(hops[2]))
        val a = open(first, 3)
        val request = pick(a.get())
        controller = open(second, 1)
        answer(a.get(), request, added)
        assertEquals(hops, a.get().proxyList.map { it.id })
        assertEquals(hops[2].toString(), DataStore.serverProtocol)
        // Its Apply stores nothing either.
        a.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("A's editor to close") { a.get().isFinishing }
        assertEquals(hops, stored(first).proxies)
        assertEquals(listOf(hops[2]), stored(second).proxies)
        a.pause().stop().destroy()
    }

    // B claims the draft as it opens, before it writes anything into it or shows its hops: A's picked hop, answered then,
    // goes nowhere, and B's draft is B's.
    @Test
    fun aPickAnsweredWhileAnotherOpenLoadsIsIgnored() {
        val hops = listOf(socks("a"), socks("b"), socks("c"))
        val added = socks("d")
        val first = chain("A", hops)
        val second = chain("B", listOf(hops[2]))
        val a = open(first, 3)
        val request = pick(a.get())
        // Created only: B has claimed the draft, and nothing has run on the main thread since.
        val b = Robolectric.buildActivity(ChainSettingsActivity::class.java, intent(second)).create()
        answer(a.get(), request, added)
        controller = b.start().resume().visible()
        await("B's hops") { controller.get().proxyList.size == 1 }
        assertEquals(hops, a.get().proxyList.map { it.id })
        assertEquals(hops[2].toString(), DataStore.serverProtocol)
        a.pause().stop().destroy()
    }

    // Apply right after the picker answers stores the picked hop, in a stored chain and as a new chain's first hop.
    @Test
    fun applyRightAfterAPickStoresTheHop() {
        val hops = listOf(socks("a"), socks("b"))
        val added = socks("c")
        val chain = chain("Chain", hops)
        val a = open(chain, 2)
        answer(a.get(), pick(a.get()), added)
        a.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the chain to be stored") { stored(chain).proxies == hops + added }
        a.pause().stop().destroy()

        val before = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_CHAIN) }.toSet()
        controller = Robolectric.buildActivity(ChainSettingsActivity::class.java, Intent(RuntimeEnvironment.getApplication(), ChainSettingsActivity::class.java)).setup()
        await("the new chain's form") { applyEnabled(controller.get()) }
        answer(controller.get(), pick(controller.get()), added)
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the new chain to be stored") {
            ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_CHAIN) }.filter { it !in before }.singleOrNull()?.let { stored(it).proxies } == listOf(added)
        }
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
