package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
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
import org.robolectric.shadows.ShadowDialog
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.utils.PackageCache

/** Add to apps never saves a rule whose Tailcat target was removed while the refusal was open. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RouteSettingsActivityTailcatTest {
    private val originalRunner = TailcatTools.runner
    private lateinit var controller: ActivityController<RouteSettingsActivity>

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        TailcatTools.runner = FakeTailcatTools()
        PackageCache.packageMap = mapOf("test.ssh" to 10001, "test.term" to 10003)
        PackageCache.installedApps = emptyMap()
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
        TailcatTools.runner = originalRunner
    }

    @Test
    fun aTargetRemovedWhileTheRefusalShowsKeepsTheEditorOpen() {
        val group = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        val mac = ConfigBuilderTestEnv.io {
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group).putBean(
                    TailcatBean().apply {
                        name = "Mac"
                        // Fictional, from the address alphabet.
                        address = "tcEXAMPLEonlyNOTaREALaddress" + "A".repeat(64)
                        apps = listOf("test.ssh")
                        exitNode = true
                        initializeDefaultValues()
                    },
                ),
            )
        }
        val rule = ConfigBuilderTestEnv.io {
            RuleEntity(name = "Through Mac", enabled = true, packages = setOf("test.term"), outbound = mac).apply { id = ProfileDatabase.rulesDao.createRule(this) }
        }
        val intent = Intent(RuntimeEnvironment.getApplication(), RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
        controller = Robolectric.buildActivity(RouteSettingsActivity::class.java, intent).setup()
        idle()
        controller.get().onOptionsItemSelected(RoboMenuItem(R.id.action_apply))
        await("the refusal") { (ShadowDialog.getLatestDialog() as? AlertDialog)?.getButton(DialogInterface.BUTTON_NEUTRAL)?.text == app.getString(R.string.tailcat_add_to_apps, "Mac") }
        val refusal = ShadowDialog.getLatestDialog() as AlertDialog

        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteByIds(listOf(mac)) }
        refusal.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        await("the editor to say the target is gone") {
            (ShadowDialog.getLatestDialog() as? AlertDialog)?.findViewById<TextView>(android.R.id.message)?.text?.toString() == app.getString(R.string.route_target_gone)
        }
        assertFalse(controller.get().isFinishing)
        val stored = ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.allRules() }
        assertEquals(listOf(rule.id), stored.map { it.id })
        assertEquals(setOf("test.term"), stored.single().packages)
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
