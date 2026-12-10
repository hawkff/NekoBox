package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ui.compose.EDITOR_MORE

/** The group editor's exit picker refuses a Tailcat profile with the shared hop check, and stores nothing for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GroupSettingsTailcatTest {
    @get:Rule
    val compose = createEmptyComposeRule()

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
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_MORE)).fetchSemanticsNodes().isNotEmpty() }
        // The exit is under More options.
        compose.onNodeWithTag(EDITOR_MORE).performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(GROUP_EDITOR_LAST)).fetchSemanticsNodes().isNotEmpty() }
        val last = hasText(app.getString(R.string.group_editor_last), substring = true) and hasClickAction()

        fun pickExit(id: Long) {
            // The form is taller than the test's window: the row comes into view first.
            compose.onNode(last).performScrollTo().performClick()
            var request: Int? = null
            await("the picker") { shadowOf(activity).nextStartedActivityForResult?.also { request = it.requestCode } != null }
            activity.activityResultRegistry.dispatchResult(request!!, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, id))
        }

        pickExit(mac)
        val refusal = app.getString(R.string.tailcat_chain_hop, "Mac")
        await("the refusal") { activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == refusal }
        compose.onNode(last and hasText(app.getString(R.string.group_editor_none), substring = true)).assertExists()

        pickExit(socks)
        compose.waitUntil(10_000) { compose.onAllNodes(last and hasText("Exit", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasContentDescription(app.getString(R.string.apply)) and hasClickAction()).performClick()
        await("the group to be stored") { ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(group)!!.landingProxy } == socks }
        assertEquals(-1L, ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(group)!!.frontProxy })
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
