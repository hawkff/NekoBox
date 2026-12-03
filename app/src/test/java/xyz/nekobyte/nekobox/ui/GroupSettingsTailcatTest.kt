package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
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
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ktx.app

/** The group editor's exit picker refuses a Tailcat profile with the shared hop check, and stores nothing for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GroupSettingsTailcatTest {
    private lateinit var controller: ActivityController<GroupSettingsActivity>

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    private fun add(group: Long, bean: AbstractBean) = ConfigBuilderTestEnv.io {
        ProxyEntity(groupId = group).putBean(bean.apply { initializeDefaultValues() }).let { ProfileDatabase.proxyDao.addProxy(it) }
    }

    @Test
    fun theExitPickerRefusesATailcatProfile() {
        val group = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }
        val mac = add(
            group,
            TailcatBean().apply {
                name = "Mac"
                // Fictional: the alphabet and length of an address, nothing more.
                address = "tcEXAMPLEonlyNOTaREALaddress" + "A".repeat(64)
                apps = listOf("test.ssh")
            },
        )
        val socks = add(
            group,
            SOCKSBean().apply {
                name = "Exit"
                serverAddress = "192.0.2.1"
                serverPort = 1080
            },
        )
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, group)
        controller = Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup()
        val activity = controller.get()
        await("the stored group") { DataStore.editingId == group && DataStore.groupName == "Work" && activity.findViewById<View>(R.id.last).hasOnClickListeners() }

        fun pickExit(id: Long) {
            activity.findViewById<View>(R.id.last).performClick()
            var request: Int? = null
            await("the picker") { shadowOf(activity).nextStartedActivityForResult?.also { request = it.requestCode } != null }
            activity.activityResultRegistry.dispatchResult(request!!, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, id))
        }

        pickExit(mac)
        val refusal = app.getString(R.string.tailcat_chain_hop, "Mac")
        await("the refusal") { activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == refusal }
        assertEquals(0, DataStore.landingProxyTmp)

        pickExit(socks)
        await("the exit") { DataStore.landingProxy == socks && DataStore.landingProxyTmp != 0 }
        activity.onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the group to be stored") { ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(group)!!.landingProxy } == socks }
    }

    // A's picker answers after B's editor claimed the shared draft: the pick goes nowhere, and B's exit stays B's.
    @Test
    fun aPickForAnEditorWhoseDraftWasTakenIsIgnored() {
        fun group(name: String) = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = name, userOrder = 1L)) }
        val first = group("A")
        val second = group("B")
        val socks = add(
            first,
            SOCKSBean().apply {
                name = "Exit"
                serverAddress = "192.0.2.1"
                serverPort = 1080
            },
        )
        fun open(id: Long) = Robolectric.buildActivity(
            GroupSettingsActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, id),
        ).setup()
        val a = open(first)
        await("A's form") { DataStore.editingId == first && DataStore.groupName == "A" && a.get().findViewById<View>(R.id.last).hasOnClickListeners() }
        a.get().findViewById<View>(R.id.last).performClick()
        var request: Int? = null
        await("A's picker") { shadowOf(a.get()).nextStartedActivityForResult?.also { request = it.requestCode } != null }
        controller = open(second)
        await("B's form") { DataStore.editingId == second && DataStore.groupName == "B" }
        a.get().activityResultRegistry.dispatchResult(request!!, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, socks))
        await("A's answer") { true }
        assertEquals(-1L, DataStore.landingProxy)
        assertEquals(0, DataStore.landingProxyTmp)
        a.pause().stop().destroy()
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
