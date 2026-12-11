package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.PopupMenu
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.fmt.toUniversalLink
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.compose.APP_BAR
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
import xyz.nekobyte.nekobox.ui.profile.ProfileSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TailcatSettingsActivity
import xyz.nekobyte.nekobox.utils.PackageCache
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.widget.QRCodeDialog
import java.io.File

/**
 * Tailcat on screen: a row's tap offers the editor and selects nothing, its second line and its inert reason, the rule
 * editor's refusal of apps outside the profile's list; the Tailcat screen's cards, their sharing, and every import that
 * lands there. Screenshots go to files/tailcat-shots on external storage; the address and the key in them are fictional.
 */
@RunWith(AndroidJUnit4::class)
class TailcatScreensDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val bundledTools = TailcatTools.runner
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val shots = File(context.getExternalFilesDir(null), "tailcat-shots").apply { mkdirs() }
    private val shell = "com.android.shell"
    private val settings = "com.android.settings"
    private var group = 0L
    private var selected = 0L
    private var savedGroup = 0L
    private var savedProxy = 0L
    private var savedDraft = ""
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
        savedDraft = DataStore.routePackages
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
        TailcatTools.runner = bundledTools
        TailcatRowStates.update(null)
        ProfileDatabase.rulesDao.allRules().filter { it.outbound == mac.id }.forEach { ProfileManager.deleteRule(it.id) }
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
        DataStore.selectedGroup = savedGroup
        DataStore.selectedProxy = savedProxy
        DataStore.routePackages = savedDraft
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
                scenario.onActivity { it.show(Destination.Proxies) }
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
            // The screen is built ahead, hidden: it shows once the transaction has run.
            scenario.onActivity {
                it.show(Destination.Groups)
                it.supportFragmentManager.executePendingTransactions()
            }
            // A row reads out its name first.
            val row = hasTestTag(GROUP_ROW) and hasContentDescription("Tailcat test. ", substring = true)
            // A lazy list composes only the rows in view: it scrolls to the row once a read has brought it.
            val listed = SystemClock.uptimeMillis() + 10_000
            while (runCatching { compose.onNodeWithTag(GROUP_LIST).performScrollToNode(row) }.isFailure) {
                check(SystemClock.uptimeMillis() < listed) { "the group never showed" }
                Thread.sleep(200)
            }
            compose.onNode(row).performClick()
            settle()
            compose.onNode(hasText(context.getString(R.string.share)) and hasClickAction() and hasAnyAncestor(row)).performClick()
            settle()
            compose.onNode(hasText(context.getString(R.string.group_copy_profiles)) and hasClickAction()).performClick()
            val asks = context.resources.getQuantityString(R.plurals.tailcat_bulk_share, 1, 1)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(asks)).fetchSemanticsNodes().isNotEmpty() }
            shoot("group-share-confirm.png")
            compose.onNode(hasText(context.getString(R.string.share)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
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
            await("the note") { compose.onAllNodes(hasTestTag(ROUTE_EDITOR_TAILCAT_NOTE) and hasText(refusal)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(context.getString(R.string.apply)).performClick()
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
        ActivityScenario.launch<RouteSettingsActivity>(intent).use {
            settle()
            await("the helper") { compose.onAllNodes(hasTestTag(ROUTE_EDITOR_TAILCAT_NOTE) and hasText(context.getString(R.string.tailcat_rule_helper, "Mac"))).fetchSemanticsNodes().isNotEmpty() }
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

    // The Tailcat screen: what each profile is set to, and apart from it what the running service reports.
    @Test
    fun theTailcatScreenShowsEachProfileAndItsState() {
        // Writes from the card check the profile as any write does; upstream's parser refuses the fictional address.
        TailcatTools.runner = TailcatTools.Runner { command, input -> if (command == "parse") PARSED else bundledTools.run(command, input) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            scenario.onActivity { it.show(Destination.Tailcat) }
            settle()
            awaitCard("Mac")
            // A name that repeats an address shows as the profile's number.
            val pasted = "tc" + "Pasted0123456789".repeat(4)
            val named = ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group, userOrder = 3L).putBean(
                    TailcatBean().apply {
                        name = pasted
                        initializeDefaultValues()
                    },
                ),
            )
            awaitCard("#$named")
            assertTrue(compose.onAllNodes(hasText(pasted, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            onCard("Mac", hasText(context.resources.getQuantityString(R.plurals.route_words_apps, 1, 1))).assertExists()
            onCard("Mac", hasText(context.getString(R.string.tailcat_exit_node_on))).assertExists()
            fun state() = onCard("Mac", hasTestTag(TAILCAT_STATE))
            // No service: nothing runs, so nothing is reported.
            state().assertTextEquals(context.getString(R.string.tailcat_vpn_off))
            shoot("screen-vpn-off.png")
            scenario.onActivity { it.serviceStates.value = BaseService.State.Connected }
            compose.waitForIdle()
            state().assertTextEquals(context.getString(R.string.tailcat_no_problem))
            TailcatRowStates.update(JSONObject().put(mac.id.toString(), context.getString(R.string.tailcat_stopped)).toString())
            compose.waitForIdle()
            state().assertTextEquals(context.getString(R.string.tailcat_stopped))
            shoot("screen-reason.png")

            // TalkBack: the rows say what a tap does, and the apps' row names its apps.
            fun clickLabel(text: String) = onCard("Mac", hasClickAction() and hasAnyDescendant(hasText(text))).fetchSemanticsNode().config[SemanticsActions.OnClick].label
            assertEquals(context.getString(R.string.select_apps), clickLabel(context.resources.getQuantityString(R.plurals.route_words_apps, 1, 1)))
            assertEquals(context.getString(R.string.tailcat_key_copy), clickLabel(context.getString(R.string.tailcat_key)))
            onCard("Mac", hasContentDescription(label(shell))).assertExists()

            // A dead service's last state does not stay on the cards.
            scenario.onActivity { it.onBinderDied() }
            compose.waitForIdle()
            state().assertTextEquals(context.getString(R.string.tailcat_vpn_off))

            // The key's row copies this device's public key.
            NekoBox.trySetPrimaryClip("before")
            onCard("Mac", hasText(context.getString(R.string.tailcat_key))).performClick()
            await("the copied key") { clip() == (mac.tailcatBean!!.clientPublicKey to false) }

            // The apps' row opens one picker with the profile's list, even when tapped twice; its answer, kept when the
            // picker is rebuilt, lands in that profile, and the editors' draft is left alone.
            DataStore.routePackages = "editor.draft"
            // Two taps before the picker comes up: the screen is still there for the second.
            onCard("Mac", hasText(context.resources.getQuantityString(R.plurals.route_words_apps, 1, 1))).performTouchInput {
                click()
                click()
            }
            await("the picker") { resumed() is AppPickerActivity }
            settle()
            assertEquals(1, pickers().size)
            val picker = resumed() as AppPickerActivity
            // The picker's ⋮ is the one in a top bar: the cards behind it have their own.
            compose.onNode(hasContentDescription(context.getString(R.string.more_options)) and hasAnyAncestor(hasTestTag(GLASS_BAR) or hasTestTag(APP_BAR))).performClick()
            compose.onNodeWithText(context.getString(R.string.clear_selections)).performClick()
            settle()
            instrumentation.runOnMainSync { picker.recreate() }
            await("the rebuilt picker") { (resumed() as? AppPickerActivity)?.let { it !== picker } == true }
            val rebuilt = resumed()!!
            instrumentation.runOnMainSync { rebuilt.finish() }
            await("the picked apps") { (ProfileDatabase.proxyDao.getById(mac.id)!!.requireBean() as TailcatBean).apps.isNullOrEmpty() }
            assertEquals("editor.draft", DataStore.routePackages)
            ProfileDatabase.proxyDao.updateBean(mac.id, mac.tailcatBean!!)
            compose.waitForIdle()

            // A profile that changed between the card and the confirmation is not shared.
            onCard("Mac", hasContentDescription(context.getString(R.string.more_options))).performClick()
            compose.onNodeWithText(context.getString(R.string.tailcat_copy_address), useUnmergedTree = true).performClick()
            await("the dialog") { instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(context.getString(R.string.tailcat_share_confirm))?.isNotEmpty() == true }
            ProfileDatabase.proxyDao.updateBean(mac.id, mac.tailcatBean!!.clone().apply { exitNode = false })
            instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
            await("the refusal") { snackbar(scenario) == context.getString(R.string.tailcat_changed_target) }
            // The clipboard still holds the key copied above.
            assertEquals(mac.tailcatBean!!.clientPublicKey, clip()?.first)
            ProfileDatabase.proxyDao.updateBean(mac.id, mac.tailcatBean!!)
            compose.waitForIdle()

            // The address is shared only after a confirmation, copied as sensitive, and its code shown in a secure window.
            onCard("Mac", hasContentDescription(context.getString(R.string.more_options))).performClick()
            compose.onNodeWithText(context.getString(R.string.tailcat_copy_address), useUnmergedTree = true).performClick()
            confirm(context.getString(R.string.tailcat_share_confirm), "screen-share-confirm.png")
            await("the copied address") { clip() == (mac.tailcatBean!!.address to true) }
            onCard("Mac", hasContentDescription(context.getString(R.string.more_options))).performClick()
            compose.onNodeWithText(context.getString(R.string.share_qr_nfc), useUnmergedTree = true).performClick()
            confirm(context.getString(R.string.tailcat_share_confirm), "screen-code-confirm.png")
            var secure: Boolean? = null
            await("the code") {
                scenario.onActivity { activity -> secure = codeIn(activity.supportFragmentManager)?.dialog?.takeIf { it.isShowing }?.window?.let { it.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 } }
                secure != null
            }
            assertEquals(true, secure)
            // The address stays out of the saved state, and a code restored without it closes.
            var saved = ByteArray(0)
            scenario.onActivity { activity ->
                val state = Bundle()
                instrumentation.callActivityOnSaveInstanceState(activity, state)
                saved = Parcel.obtain().run {
                    writeBundle(state)
                    marshall().also { recycle() }
                }
            }
            val address = mac.tailcatBean!!.address!!
            assertFalse(String(saved, Charsets.UTF_16LE).contains(address) || String(saved, Charsets.UTF_8).contains(address))
            scenario.recreate()
            settle()
            // The rebuilt screen lists the profiles once it has read them again.
            awaitCard("Mac")
            var restored: Boolean? = null
            scenario.onActivity { restored = codeIn(it.supportFragmentManager)?.dialog?.isShowing }
            assertNotEquals(true, restored)

            // The guide opens in the browser; here the start is caught and nothing opens.
            val guide = object : Instrumentation.ActivityMonitor() {
                var seen: Intent? = null

                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                    if (intent.action != Intent.ACTION_VIEW || intent.data?.toString() != TailcatFragment.GUIDE) return null
                    seen = intent
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
            }
            instrumentation.addMonitor(guide)
            try {
                compose.onNodeWithTag(TAILCAT_LIST).performScrollToNode(hasText(context.getString(R.string.tailcat_guide)))
                compose.onNodeWithText(context.getString(R.string.tailcat_guide), useUnmergedTree = true).performClick()
                await("the guide's start") { guide.seen != null }
            } finally {
                instrumentation.removeMonitor(guide)
            }
        }
    }

    // The Tailcat screen in the screenshot palettes, glass off and on; a second profile has no apps and no key.
    @Test
    fun theTailcatScreenInEachLook() {
        val saved = listOf(DataStore.appTheme, DataStore.nightTheme)
        val savedYou = DataStore.materialYou
        val savedGlass = DataStore.liquidGlass
        ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group, userOrder = 3L).putBean(
                TailcatBean().apply {
                    name = "Laptop"
                    initializeDefaultValues()
                },
            ),
        )
        fun look(theme: Int, night: Int, materialYou: Boolean, glass: Boolean) {
            DataStore.appTheme = theme
            DataStore.nightTheme = night
            DataStore.materialYou = materialYou
            DataStore.liquidGlass = glass
            Theme.currentNightMode = -1
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(Theme.getNightMode()) }
        }
        try {
            for ((name, theme, night, materialYou) in listOf(
                Look("light", Theme.PINK, 2, false),
                Look("dark", Theme.DARK_HIGH_CONTRAST, 1, false),
                Look("amoled", Theme.AMOLED, 1, false),
                Look("nord-material-you", Theme.NORD, 1, true),
            )) {
                for (glass in listOf(false, true)) {
                    look(theme, night, materialYou, glass)
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        settle()
                        scenario.onActivity {
                            it.show(Destination.Tailcat)
                            it.serviceStates.value = BaseService.State.Connected
                        }
                        TailcatRowStates.update(JSONObject().put(mac.id.toString(), context.getString(R.string.tailcat_key_busy)).toString())
                        settle()
                        awaitCard("Laptop")
                        shoot("screen-$name-glass-${if (glass) "on" else "off"}.png")
                        if (name == "dark" && !glass) {
                            compose.onNodeWithContentDescription(context.getString(R.string.add), useUnmergedTree = true).performClick()
                            shoot("screen-add-sheet.png")
                            // Back closes the sheet. The drawer lists Tailcat between Tailscale and Nebula, checked while its
                            // screen shows.
                            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                            compose.waitForIdle()
                            scenario.onActivity { it.openDrawer() }
                            compose.waitUntil(5_000) { compose.drawerItems().isNotEmpty() }
                            shoot("drawer.png")
                            val items = compose.drawerItems()
                            val tailscale = context.getString(R.string.tailscale)
                            assertEquals(
                                listOf(tailscale, context.getString(R.string.action_tailcat), context.getString(R.string.nebula)),
                                items.map { item -> item.label }.dropWhile { label -> label != tailscale }.take(3),
                            )
                            assertEquals(listOf(context.getString(R.string.action_tailcat)), items.filter { item -> item.selected }.map { item -> item.label })
                        }
                    }
                }
            }
        } finally {
            look(saved[0], saved[1], savedYou, savedGlass)
        }
    }

    private data class Look(val name: String, val theme: Int, val night: Int, val materialYou: Boolean)

    // Each way in that imports a Tailcat address ends on the Tailcat screen with the new profile. Upstream's parser
    // refuses the fictional address, so only its answer is faked here.
    @Test
    fun everyImportOfATailcatAddressLandsOnTheTailcatScreen() {
        TailcatTools.runner = TailcatTools.Runner { command, input -> if (command == "parse") PARSED else bundledTools.run(command, input) }
        val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
        val file = File(context.cacheDir, "tailcat-address.txt").apply { writeText(address) }
        fun imported() = ProfileDatabase.proxyDao.getByGroup(group).count { it.type == ProxyEntity.TYPE_TAILCAT } - 1
        fun MainActivity.home() = supportFragmentManager.findFragmentByTag(Destination.Home.toString()) as ConfigurationFragment
        fun landed(count: Int) {
            await("the import") { imported() == count }
            await("the Tailcat screen") { (resumed() as? MainActivity)?.let { onMain { it.currentScreen() } } is TailcatFragment }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            // Home's Add: from the clipboard, through the import preview.
            NekoBox.trySetPrimaryClip(address)
            scenario.onActivity { it.home().run { onMenuItemClick(toolbar.menu.findItem(R.id.action_import_clipboard)) } }
            importInPreview("home-clipboard-preview.png")
            landed(1)

            // Home's Add: from a file.
            scenario.onActivity { it.show(Destination.Home) }
            settle()
            withPickedFile(Uri.fromFile(file)) { scenario.onActivity { it.home().run { onMenuItemClick(toolbar.menu.findItem(R.id.action_import_file)) } } }
            importInPreview("home-file-preview.png")
            landed(2)

            // The Tailcat screen's own Add: the clipboard and a file.
            compose.onNodeWithContentDescription(context.getString(R.string.add), useUnmergedTree = true).performClick()
            compose.onNodeWithText(context.getString(R.string.action_import), useUnmergedTree = true).performClick()
            landed(3)
            withPickedFile(Uri.fromFile(file)) {
                compose.onNodeWithContentDescription(context.getString(R.string.add), useUnmergedTree = true).performClick()
                compose.onNodeWithText(context.getString(R.string.action_import_file), useUnmergedTree = true).performClick()
            }
            landed(4)
            shoot("screen-imported.png")

            // A file that cannot be read: a fixed message; neither its name nor the error's text is shown or logged.
            val marker = "tailcat-unreadable-" + System.nanoTime()
            instrumentation.uiAutomation.executeShellCommand("logcat -c").close()
            withPickedFile(Uri.fromFile(File(context.cacheDir, "$marker.txt"))) {
                compose.onNodeWithContentDescription(context.getString(R.string.add), useUnmergedTree = true).performClick()
                compose.onNodeWithText(context.getString(R.string.action_import_file), useUnmergedTree = true).performClick()
            }
            await("the failure") { snackbar(scenario) == context.getString(R.string.action_import_err) }
            val log = instrumentation.uiAutomation.executeShellCommand("logcat -d").let { ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText() }
            assertFalse(marker in log)
            assertEquals(4, imported())
        }

        // A link opened from elsewhere, through the import preview.
        val link = TailcatBean().apply {
            this.address = address
            initializeDefaultValues()
        }.toUniversalLink()
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(link))).use {
            importInPreview("link-preview.png")
            landed(5)
        }

        // The scanner, with a picture of the code that tailcat serve --qr prints.
        val code = File(context.cacheDir, "tailcat-code.png")
        val matrix = QRCodeWriter().encode(address, BarcodeFormat.QR_CODE, 600, 600)
        Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until 600) for (y in 0 until 600) setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
        }.compress(Bitmap.CompressFormat.PNG, 100, code.outputStream())
        ActivityScenario.launch(ScannerActivity::class.java).use { scenario ->
            settle()
            withPickedFile(Uri.fromFile(code)) {
                scenario.onActivity {
                    val item = PopupMenu(it, it.window.decorView).apply { menuInflater.inflate(R.menu.scanner_menu, menu) }.menu.findItem(R.id.action_import_file)
                    it.onOptionsItemSelected(item)
                }
            }
            importInPreview("scanner-preview.png")
            landed(6)
        }
        file.delete()
        code.delete()
    }

    // A node of the card of the profile [name]; other Tailcat profiles on the device have cards of their own.
    private fun onCard(name: String, matcher: SemanticsMatcher) = compose.onNode(matcher and hasAnyAncestor(hasTestTag(TAILCAT_CARD) and hasAnyDescendant(hasText(name))), useUnmergedTree = true)

    // The cards come from the database once the screen has read it.
    private fun awaitCard(name: String) {
        try {
            compose.waitUntil(20_000) { compose.onAllNodes(hasText(name) and hasAnyAncestor(hasTestTag(TAILCAT_CARD)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("No card of $name in:\n" + compose.onAllNodes(isRoot(), useUnmergedTree = true).printToString(), e)
        }
    }

    // The first fetch of a subscription imported from a link brings a Tailcat profile: the Tailcat screen opens.
    @Test
    fun aSubscriptionThatBringsATailcatProfileOpensTheTailcatScreen() {
        TailcatTools.runner = TailcatTools.Runner { command, input -> if (command == "parse") PARSED else bundledTools.run(command, input) }
        val name = "Tailcat test subscription " + System.nanoTime()
        val file = File(File(context.cacheDir, "share").apply { mkdirs() }, "tailcat-subscription.txt").apply { writeText("tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)) }
        val content = FileProvider.getUriForFile(context, "${context.packageName}.cache", file)
        val link = Uri.parse("sn://subscription?url=${Uri.encode(content.toString())}&name=${Uri.encode(name)}")
        fun subscriptions() = ProfileDatabase.groupDao.allGroups().filter { it.name == name }
        try {
            ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(link)).use {
                confirm(context.getString(R.string.subscription_import), "subscription-confirm.png")
                await("the subscription's Tailcat profile") { subscriptions().any { group -> ProfileDatabase.proxyDao.getByGroup(group.id).any { it.type == ProxyEntity.TYPE_TAILCAT } } }
                await("the Tailcat screen") { (resumed() as? MainActivity)?.let { onMain { it.currentScreen() } } is TailcatFragment }
            }
        } finally {
            for (group in subscriptions()) {
                ProfileDatabase.proxyDao.deleteAll(group.id)
                ProfileDatabase.groupDao.deleteById(group.id)
            }
            file.delete()
        }
    }

    // While it runs, the system's file picker answers with [uri] at once.
    private fun withPickedFile(uri: Uri, pick: () -> Unit) {
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent) = if (intent.action == Intent.ACTION_GET_CONTENT) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri)) else null
        }
        instrumentation.addMonitor(picker)
        try {
            pick()
            settle()
        } finally {
            instrumentation.removeMonitor(picker)
        }
    }

    private fun codeIn(manager: FragmentManager): QRCodeDialog? = manager.fragments.firstNotNullOfOrNull { it as? QRCodeDialog ?: codeIn(it.childFragmentManager) }

    // Waits for the import preview, shoots it to [shot] and imports every profile it lists: the same address imported
    // again comes unticked as a duplicate.
    private fun importInPreview(shot: String) {
        await("the import preview") { resumed() is ImportPreviewActivity }
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag(IMPORT_ROW)).fetchSemanticsNodes().isNotEmpty() }
        shoot(shot)
        compose.onNodeWithText(context.getString(R.string.import_preview_select_all)).performClick()
        compose.onNodeWithTag(IMPORT_CONFIRM).performClick()
    }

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

    // Every app picker alive, whatever its stage.
    private fun pickers() = onMain {
        Stage.values().flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }.filterIsInstance<AppPickerActivity>().distinct()
    }

    private fun resumed() = onMain { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }

    // Views are read on the main thread.
    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return value!!.getOrThrow()
    }

    private fun shoot(name: String) {
        // The rule's clock drives Compose: what the test changed shows once it has caught up.
        compose.waitForIdle()
        settle()
        File(shots, name).outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val PARSED = """{"ok":true,"hybrid":false,"psk":true,"relay":"default"}"""
    }

    private fun settle() {
        // The rule's clock drives Compose: the shell shows a screen once it has caught up.
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_500)
        instrumentation.waitForIdleSync()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            // The rule's clock drives Compose: what the shell shows comes as it catches up.
            compose.waitForIdle()
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }
}
