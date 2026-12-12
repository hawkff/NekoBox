package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.ComponentName
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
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
    @get:Rule
    val compose = createEmptyComposeRule()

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

    private fun macAndRule(): Pair<Long, RuleEntity> {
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
        return mac to rule
    }

    private fun openAndRefuse(rule: RuleEntity): AlertDialog {
        val intent = Intent(RuntimeEnvironment.getApplication(), RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
        controller = Robolectric.buildActivity(RouteSettingsActivity::class.java, intent).setup()
        save()
        await("the refusal") { (ShadowDialog.getLatestDialog() as? AlertDialog)?.getButton(DialogInterface.BUTTON_NEUTRAL)?.text == app.getString(R.string.tailcat_add_to_apps, "Mac") }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun message(dialog: android.app.Dialog?) = (dialog as? AlertDialog)?.findViewById<TextView>(android.R.id.message)?.text?.toString()

    // A new dialog saying [text], other than [after].
    private fun awaitDialog(text: String, after: android.app.Dialog? = null) = await("\"$text\"") {
        ShadowDialog.getLatestDialog().let { it !== after && message(it) == text }
    }.let { ShadowDialog.getLatestDialog() as AlertDialog }

    private fun assertRuleKept(rule: RuleEntity) {
        assertFalse(controller.get().isFinishing)
        val stored = ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.allRules() }
        assertEquals(listOf(rule.id), stored.map { it.id })
        assertEquals(setOf("test.term"), stored.single().packages)
    }

    @Test
    fun aTargetRemovedWhileTheRefusalShowsKeepsTheEditorOpen() {
        val (mac, rule) = macAndRule()
        val refusal = openAndRefuse(rule)
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteByIds(listOf(mac)) }
        refusal.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        val gone = awaitDialog(app.getString(R.string.route_target_gone), refusal)
        assertRuleKept(rule)
        // Dismissed, then Save again: the rule's write itself finds the target gone.
        gone.dismiss()
        save()
        awaitDialog(app.getString(R.string.route_target_gone), gone)
        assertRuleKept(rule)
    }

    // The target changed so that it takes the rule; while the question shows it changes once more: OK asks again
    // about it as it is now, and the second OK saves.
    @Test
    fun aSecondChangeWhileTheReconfirmationShowsAsksAgain() {
        val (mac, rule) = macAndRule()
        val refusal = openAndRefuse(rule)
        fun change(edit: TailcatBean.() -> Unit) {
            val bean = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(mac)!!.requireBean() as TailcatBean }.apply(edit)
            runBlocking(Dispatchers.IO) { ProfileManager.updateBean(mac, bean) }
        }
        change { apps = listOf("test.ssh", "test.term") }
        refusal.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        val question = awaitDialog(app.getString(R.string.tailcat_target_changed, "Mac"), refusal)
        change { derpMapUrl = "https://relays.example/map.json" }
        question.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        val again = awaitDialog(app.getString(R.string.tailcat_target_changed, "Mac"), question)
        assertFalse(controller.get().isFinishing)
        again.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await("the rule to be saved") { controller.get().isFinishing }
    }

    // The target changed so that it takes the rule, and is removed while the question shows: OK finds it gone.
    @Test
    fun aTargetRemovedWhileTheReconfirmationShowsKeepsTheEditorOpen() {
        val (mac, rule) = macAndRule()
        val refusal = openAndRefuse(rule)
        val bean = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(mac)!!.requireBean() as TailcatBean }.apply { apps = listOf("test.ssh", "test.term") }
        runBlocking(Dispatchers.IO) { ProfileManager.updateBean(mac, bean) }
        refusal.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        val question = awaitDialog(app.getString(R.string.tailcat_target_changed, "Mac"), refusal)
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteByIds(listOf(mac)) }
        question.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        awaitDialog(app.getString(R.string.route_target_gone), question)
        assertRuleKept(rule)
    }

    // Save in the bar, once the rule has loaded.
    private fun save() {
        val apply = hasContentDescription(app.getString(R.string.route_editor_save))
        compose.waitUntil(10_000) { compose.onAllNodes(apply).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(apply).performClick()
    }

    // Back with a change asks before leaving; the change stays unsaved meanwhile.
    @Test
    fun backWithAChangeAsksFirst() {
        val rule = ConfigBuilderTestEnv.io { RuleEntity(name = "Port", enabled = true, port = "8443").apply { id = ProfileDatabase.rulesDao.createRule(this) } }
        val intent = Intent(RuntimeEnvironment.getApplication(), RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
        controller = Robolectric.buildActivity(RouteSettingsActivity::class.java, intent).setup()
        val ports = hasText(app.getString(R.string.route_editor_ports)) and hasSetTextAction()
        compose.waitUntil(10_000) { compose.onAllNodes(ports).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(ports).performTextReplacement("9443")
        compose.waitForIdle()
        controller.get().onBackPressedDispatcher.onBackPressed()
        idle()
        assertFalse(controller.get().isFinishing)
        assertEquals(app.getString(R.string.unsaved_changes_prompt), shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).title)
        assertEquals("8443", ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.getById(rule.id) }?.port)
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
