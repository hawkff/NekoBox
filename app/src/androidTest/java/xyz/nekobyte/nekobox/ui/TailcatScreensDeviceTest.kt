package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.profile.ProfileSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TailcatSettingsActivity
import xyz.nekobyte.nekobox.utils.PackageCache
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.widget.QRCodeDialog
import java.io.File

/**
 * Tailcat on screen: a row's tap offers the editor and selects nothing, its second line and its inert reason, the rule
 * editor's refusal of apps outside the profile's list. Screenshots go to files/tailcat-shots on external storage; the
 * address and the key in them are fictional.
 */
@RunWith(AndroidJUnit4::class)
class TailcatScreensDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val shots = File(context.getExternalFilesDir(null), "tailcat-shots").apply { mkdirs() }
    private val shell = "com.android.shell"
    private val settings = "com.android.settings"
    private var group = 0L
    private var selected = 0L
    private var savedGroup = 0L
    private var savedProxy = 0L
    private lateinit var mac: ProxyEntity

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        // The row names its app once the installed apps are read.
        PackageCache.awaitLoadSync()
        savedGroup = DataStore.selectedGroup
        savedProxy = DataStore.selectedProxy
        group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Tailcat test", userOrder = 1_000_000L))
        selected = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group, userOrder = 1L).putBean(
                SOCKSBean().applyDefaultValues().apply {
                    name = "Tailcat test main"
                    serverAddress = "192.0.2.1"
                    serverPort = 1080
                },
            ),
        )
        mac = ProxyEntity(groupId = group, userOrder = 2L).putBean(
            TailcatBean().apply {
                name = "Mac"
                // Fictional: the alphabet and length of an address, nothing more.
                address = "tcEXAMPLEonlyNOTaREALaddress" + "A".repeat(64)
                clientPrivateKey = "privkey:" + "1".repeat(64)
                clientPublicKey = "nodekey:" + "2".repeat(64)
                apps = listOf(shell)
                exitNode = true
                initializeDefaultValues()
            },
        ).apply { id = ProfileDatabase.proxyDao.addProxy(this) }
        DataStore.selectedGroup = group
        DataStore.selectedProxy = selected
    }

    @After
    fun tearDown() = runBlocking {
        TailcatRowStates.update(null)
        ProfileDatabase.rulesDao.allRules().filter { it.outbound == mac.id }.forEach { ProfileManager.deleteRule(it.id) }
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
        DataStore.selectedGroup = savedGroup
        DataStore.selectedProxy = savedProxy
    }

    private fun label(packageName: String) = context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(packageName, 0)).toString()

    @Test
    fun aTapOnATailcatRowOffersItsEditorAndSelectsNothing() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            lateinit var list: RecyclerView
            scenario.onActivity { list = (it.currentScreen() as ConfigurationFragment).adapter.groupFragments.getValue(group).configurationListView }
            await("the Tailcat row") { onMain { row(list, "Mac") != null } }
            assertEquals("${TailcatBean.SERVER_NAME} · ${label(shell)}", onMain { row(list, "Mac")!!.findViewById<TextView>(R.id.profile_address).text.toString() })

            instrumentation.runOnMainSync { row(list, "Mac")!!.performClick() }
            await("the snackbar") { snackbar(scenario) == context.getString(R.string.tailcat_not_selectable) }
            assertEquals(context.getString(R.string.edit), scenario.text(com.google.android.material.R.id.snackbar_action))
            assertEquals(selected, DataStore.selectedProxy)
            // Edit opens the profile's editor.
            instrumentation.runOnMainSync { scenarioView(scenario, com.google.android.material.R.id.snackbar_action)!!.performClick() }
            await("the editor") { resumed() is TailcatSettingsActivity }
            resumed()?.let { editor -> instrumentation.runOnMainSync { editor.finish() } }
            await("the list again") { resumed() is MainActivity }

            // Sharing the address asks first and copies it as sensitive; no configuration is exported.
            NekoBox.trySetPrimaryClip("before")
            instrumentation.runOnMainSync {
                val holder = list.getChildViewHolder(row(list, "Mac")!!) as ConfigurationGroupFragment.ConfigurationHolder
                assertNotNull(holder.rowMenu(holder.view, mac.id)!!.menu.findItem(R.id.action_share))
                val share = holder.shareMenu(holder.view, mac.id)!!.menu
                assertNull(share.findItem(R.id.action_group_configuration))
                share.performIdentifierAction(R.id.action_standard_clipboard, 0)
            }
            confirm(context.getString(R.string.tailcat_share_confirm), "row-share-confirm.png")
            await("the copied address") { clip() == (mac.tailcatBean!!.address to true) }

            // Its code is shown in a secure window, kept out of Recents and screenshots; other codes are not.
            fun showCode(name: String, id: Long) = instrumentation.runOnMainSync {
                val holder = list.getChildViewHolder(row(list, name)!!) as ConfigurationGroupFragment.ConfigurationHolder
                holder.shareMenu(holder.view, id)!!.menu.performIdentifierAction(R.id.action_standard_qr, 0)
            }

            // Whether the code showing now has a secure window; null while none shows.
            fun codeSecure(): Boolean? {
                var secure: Boolean? = null
                scenario.onActivity { activity ->
                    codeIn(activity.supportFragmentManager)?.dialog?.takeIf { it.isShowing }?.let { secure = it.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
                }
                return secure
            }
            fun closeCode() {
                scenario.onActivity { codeIn(it.supportFragmentManager)?.dismiss() }
                await("the code closed") { codeSecure() == null }
            }
            showCode("Mac", mac.id)
            confirm(context.getString(R.string.tailcat_share_confirm), "row-code-confirm.png")
            await("the Tailcat code") { codeSecure() != null }
            assertEquals(true, codeSecure())
            closeCode()
            showCode("Tailcat test main", selected)
            await("the other code") { codeSecure() != null }
            assertEquals(false, codeSecure())
            closeCode()

            // While the service runs, why the profile serves no app takes the latency's place.
            TailcatRowStates.update(JSONObject().put(mac.id.toString(), context.getString(R.string.tailcat_stopped)).toString())
            await("the inert reason") { onMain { row(list, "Mac")?.findViewById<TextView>(R.id.profile_status)?.text?.toString() } == context.getString(R.string.tailcat_stopped) }
            shoot("row-inert-reason.png")
        }
    }

    // R1 from every place a row selects: Proxies -> Favorites offers no Connect, the selection itself is
    // refused, and the Switch dialog leaves the row out also after a live update.
    @Test
    fun noRowSelectsATailcatProfile() {
        val savedFavorites = DataStore.configurationStore.getString(Key.FAVORITE_PROFILES)
        val list = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Tailcat test list", type = GroupType.PROXIES, userOrder = 1_000_001L))
        ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = list).putBean(
                SOCKSBean().applyDefaultValues().apply {
                    serverAddress = "198.51.100.7"
                    serverPort = 1080
                },
            ),
        )
        DataStore.updateFavoriteProfiles { it + mac.id }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                settle()
                scenario.onActivity { it.displayFragmentWithId(R.id.nav_proxies) }
                settle()
                lateinit var proxies: ConfigurationFragment
                scenario.onActivity {
                    proxies = it.currentScreen() as ConfigurationFragment
                    proxies.groupPager.setCurrentItem(proxies.adapter.groupList.indexOfFirst { group -> group.id == FAVORITES_GROUP_ID }, false)
                }
                settle()
                await("the favorite row") { onMain { proxies.adapter.groupFragments[FAVORITES_GROUP_ID]?.configurationListView?.let { row(it, "Mac") } != null } }
                instrumentation.runOnMainSync {
                    val rows = proxies.adapter.groupFragments.getValue(FAVORITES_GROUP_ID).configurationListView
                    val holder = rows.getChildViewHolder(row(rows, "Mac")!!) as ConfigurationGroupFragment.ConfigurationHolder
                    val menu = holder.rowMenu(holder.view, mac.id)!!.menu
                    assertNull(menu.findItem(R.string.proxies_connect))
                    holder.selectProfile(mac.id, connect = true)
                }
                await("the refusal") { snackbar(scenario) == context.getString(R.string.tailcat_not_selectable) }
                assertEquals(selected, DataStore.selectedProxy)
            }

            ActivityScenario.launch(SwitchActivity::class.java).use { scenario ->
                settle()
                lateinit var rows: RecyclerView
                scenario.onActivity { rows = (it.supportFragmentManager.fragments.first { f -> f is ConfigurationFragment } as ConfigurationFragment).adapter.groupFragments.getValue(group).configurationListView }
                await("the list") { onMain { row(rows, "Tailcat test main") != null } }
                assertNull(onMain { row(rows, "Mac") })
                runBlocking { ProfileManager.postUpdate(mac.id) }
                settle()
                assertNull(onMain { row(rows, "Mac") })
            }
        } finally {
            DataStore.configurationStore.putString(Key.FAVORITE_PROFILES, savedFavorites.orEmpty())
            ProfileDatabase.proxyDao.deleteAll(list)
            ProfileDatabase.groupDao.deleteById(list)
        }
    }

    // A group's profiles copied as links: with a Tailcat address among them the copy asks first, with the count, and is
    // sensitive.
    @Test
    fun aGroupCopyWithATailcatAddressAsksFirst() {
        NekoBox.trySetPrimaryClip("before")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            scenario.onActivity { it.displayFragmentWithId(R.id.nav_group) }
            settle()
            lateinit var groups: GroupFragment
            scenario.onActivity {
                groups = it.currentScreen() as GroupFragment
                groups.groupListView.scrollToPosition(groups.groupAdapter.groupList.indexOfFirst { item -> item.id == group })
            }
            fun holder() = (0 until groups.groupListView.childCount).map { groups.groupListView.getChildViewHolder(groups.groupListView.getChildAt(it)) as GroupFragment.GroupHolder }.firstOrNull { it.proxyGroup.id == group }
            await("the group") { onMain { holder() } != null }
            instrumentation.runOnMainSync {
                val holder = holder()!!
                val menu = PopupMenu(holder.itemView.context, holder.itemView).apply { menuInflater.inflate(R.menu.group_share_menu, menu) }.menu
                holder.onMenuItemClick(menu.findItem(R.id.action_export_clipboard))
            }
            confirm(context.resources.getQuantityString(R.plurals.tailcat_bulk_share, 1, 1), "group-share-confirm.png")
            // The SOCKS profile's link and the address, one per line.
            await("the copied list") { clip()?.let { (text, sensitive) -> sensitive && text.orEmpty().lines().let { it.size == 2 && mac.tailcatBean!!.address in it } } == true }
        }
    }

    @Test
    fun theRuleEditorRefusesAppsOutsideTheProfilesList() {
        val rule = runBlocking {
            ProfileManager.createRule(RuleEntity(name = "Tailcat test rule", enabled = true, domains = "example.org", packages = setOf(shell, settings), outbound = mac.id))
        }
        val intent = Intent(context, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
        ActivityScenario.launch<RouteSettingsActivity>(intent).use { scenario ->
            settle()
            val refusal = context.getString(R.string.tailcat_rule_apps_outside, label(settings), "Mac")
            await("the note") { scenario.text(R.id.tailcat_note) == refusal }
            scenario.onActivity { it.findViewById<View>(R.id.action_apply).performClick() }
            settle()
            val add = context.getString(R.string.tailcat_add_to_apps, "Mac")
            // The dialog has the refusal and the way to add the app; the form's own note says it too.
            await("the refusal dialog") { instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(add)?.isNotEmpty() == true }
            assertTrue(instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByText(refusal).isNotEmpty())
            shoot("rule-editor-error.png")
            // Nothing was stored.
            assertEquals(setOf(shell, settings), ProfileDatabase.rulesDao.getById(rule.id)!!.packages)
        }

        // A rule without apps says who it sends.
        runBlocking { ProfileManager.updateRule(rule.copy(packages = emptySet())) }
        ActivityScenario.launch<RouteSettingsActivity>(intent).use { scenario ->
            settle()
            await("the helper") { scenario.text(R.id.tailcat_note) == context.getString(R.string.tailcat_rule_helper, "Mac") }
        }
    }

    // The editor of a stored profile in two palettes, the default dark one and a light one.
    @Test
    fun theEditorInTwoPalettes() {
        val savedTheme = DataStore.appTheme
        val savedNight = DataStore.nightTheme
        val intent = Intent(context, TailcatSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, mac.id)
        fun look(theme: Int, night: Int) {
            DataStore.appTheme = theme
            DataStore.nightTheme = night
            Theme.currentNightMode = -1
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(Theme.getNightMode()) }
        }
        try {
            for ((theme, name) in listOf(Theme.TEAL to "editor-light.png", Theme.DARK_HIGH_CONTRAST to "editor-dark.png")) {
                look(theme, night = 2)
                ActivityScenario.launch<TailcatSettingsActivity>(intent).use { scenario ->
                    settle()
                    assertEquals(context.getString(R.string.tailcat_key_sum, "nodekey:" + "2".repeat(64)), scenario.preferenceSummary("tailcatKey"))
                    shoot(name)
                }
            }
        } finally {
            look(savedTheme, savedNight)
        }
    }

    private fun codeIn(manager: FragmentManager): QRCodeDialog? = manager.fragments.firstNotNullOfOrNull { it as? QRCodeDialog ?: codeIn(it.childFragmentManager) }

    // Waits for the dialog that says [message], shoots it to [shot] and taps its positive button.
    private fun confirm(message: String, shot: String) {
        await("the dialog") { instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(message)?.isNotEmpty() == true }
        shoot(shot)
        instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    // The clipboard's text and whether it is marked sensitive.
    private fun clip() = onMain {
        context.getSystemService(ClipboardManager::class.java).primaryClip?.let { it.getItemAt(0).text?.toString() to (it.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) }
    }

    private fun row(list: RecyclerView, name: String) = (0 until list.childCount).map(list::getChildAt).firstOrNull { it.findViewById<TextView>(R.id.profile_name)?.text?.toString() == name }

    private fun <A : android.app.Activity> ActivityScenario<A>.text(id: Int): String? {
        var text: String? = null
        onActivity { text = it.findViewById<TextView>(id)?.takeIf { view -> view.visibility == View.VISIBLE }?.text?.toString() }
        return text
    }

    private fun ActivityScenario<TailcatSettingsActivity>.preferenceSummary(key: String): String? {
        var summary: String? = null
        onActivity { summary = it.child.findPreference<androidx.preference.Preference>(key)?.summary?.toString() }
        return summary
    }

    private fun <A : android.app.Activity> scenarioView(scenario: ActivityScenario<A>, id: Int): Button? {
        var view: Button? = null
        scenario.onActivity { view = it.findViewById(id) }
        return view
    }

    private fun <A : android.app.Activity> snackbar(scenario: ActivityScenario<A>) = scenario.text(com.google.android.material.R.id.snackbar_text)

    private fun resumed() = onMain { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }

    // Views are read on the main thread.
    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return value!!.getOrThrow()
    }

    private fun shoot(name: String) {
        settle()
        File(shots, name).outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_500)
        instrumentation.waitForIdleSync()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }
}
