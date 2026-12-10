package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.PopupMenu
import android.widget.TextView
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.preference.Preference
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.fmt.tailscale.acquireTailscaleState
import xyz.nekobyte.nekobox.fmt.tailscale.tailscaleRestoreDirectory
import xyz.nekobyte.nekobox.fmt.tailscale.tailscaleStateFile
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.profile.ProfileSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TailscaleEditorViewModel
import xyz.nekobyte.nekobox.ui.profile.TailscaleSettingsActivity
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Tailscale screen in Compose: one card per node with its control server and exit node, a tap opens its Status,
 * ⋮ edits or removes it (never a node the service runs, also as a chain's hop, nor one replaced meanwhile), Add opens an
 * empty editor, and the local API opens it as `tailscale`. Where a test says so, the service is stood in for.
 */
@RunWith(AndroidJUnit4::class)
class TailscaleScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var group = 0L
    private var office = 0L
    private var savedCurrent = 0L
    private val bundledBinder = TailscaleFragment.binder
    private var savedState = BaseService.State.Idle

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedCurrent = DataStore.currentProfile
        savedState = DataStore.serviceState
        group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Tailscale test", userOrder = 1_000_000L))
        fun node(name: String, order: Long, edit: TailscaleBean.() -> Unit) = ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group, userOrder = order).putBean(TailscaleBean().applyDefaultValues().apply { this.name = name }.apply(edit)))
        office = node("Office", 1L) {
            controlUrl = "https://hs.example.net"
            exitNode = "laptop"
        }
        node("Home lab", 2L) {}
    }

    @After
    fun tearDown() {
        TailscaleFragment.binder = bundledBinder
        DataStore.serviceState = savedState
        tailscaleRestoreDirectory(office).deleteRecursively()
        DataStore.currentProfile = savedCurrent
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
    }

    @Test
    fun eachNodeShowsItsSettingsAndATapOpensItsStatus() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            onCard("Office", hasText("https://hs.example.net")).assertExists()
            onCard("Office", hasText(context.getString(R.string.tailscale_exit_node) + ": laptop")).assertExists()
            onCard("Home lab", hasText("controlplane.tailscale.com")).assertExists()
            onCard("Home lab", hasText(context.getString(R.string.tailscale_exit_node) + ": " + context.getString(R.string.tailscale_status_none))).assertExists()
            val status = started { card("Office").performClick() }
            assertEquals(TailscaleStatusActivity::class.java.name, status?.component?.className)
            assertEquals(office, status?.getLongExtra(TailscaleStatusActivity.EXTRA_PROFILE_ID, 0L))
        }
    }

    @Test
    fun theMenuEditsAndRemovesANode() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            val editor = started { menu("Office", R.string.edit) }
            assertEquals(TailscaleSettingsActivity::class.java.name, editor?.component?.className)
            assertEquals(office, editor?.getLongExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, 0L))

            menu("Office", R.string.delete)
            confirmRemoval()
            await("the removal") { ProfileDatabase.proxyDao.getById(office) == null }
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("Office") and hasAnyAncestor(hasTestTag(TAILSCALE_CARD)), useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            assertFalse(ProfileDatabase.proxyDao.getByGroup(group).isEmpty())
        }
    }

    // A chain runs with Office as a hop: the service lists Office among its nodes though the chain is the current
    // profile. Neither Edit nor Remove goes ahead, and neither does either while no service has answered, though the
    // cached state says Idle, as it does before the screen's activity has bound the service.
    @Test
    fun aRunningChainHopIsNeitherEditedNorRemoved() {
        val chain = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group, userOrder = 3L).putBean(
                ChainBean().applyDefaultValues().apply {
                    name = "Via office"
                    proxies = listOf(office)
                },
            ),
        )
        DataStore.currentProfile = chain
        TailscaleFragment.binder = { service(BaseService.State.Connected, "[$office]") }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            for (item in listOf(R.string.edit, R.string.delete)) {
                assertNull(
                    started {
                        menu("Office", item)
                        awaitSnackbar(scenario, R.string.tailscale_node_in_use)
                    },
                )
                assertTrue(dialog(R.string.delete_confirm_prompt).isEmpty())
            }
            // No binder while the cached state says Idle, then a closed binder (it answers Idle): neither says stopped.
            DataStore.serviceState = BaseService.State.Idle
            for (binder in listOf<() -> INekoBoxService?>({ null }, { BaseService.Binder().apply { close() } })) {
                TailscaleFragment.binder = { binder() }
                for (item in listOf(R.string.edit, R.string.delete)) {
                    assertNull(
                        started {
                            menu("Office", item)
                            awaitSnackbar(scenario, R.string.tailscale_service_unknown)
                        },
                    )
                    assertTrue(dialog(R.string.delete_confirm_prompt).isEmpty())
                }
            }
            assertNotNull(ProfileDatabase.proxyDao.getById(office))
        }
    }

    // A core holds the node's lease from before the confirmation to after it: nothing is removed.
    @Test
    fun aNodeWhoseLeaseIsHeldIsNotRemoved() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            acquireTailscaleState(listOf(office)).use {
                menu("Office", R.string.delete)
                confirmRemoval()
                awaitSnackbar(scenario, R.string.tailscale_node_in_use)
            }
            assertNotNull(ProfileDatabase.proxyDao.getById(office))
        }
    }

    // The node's identity needs recovery (a stray file in its restore staging): the removal fails, says so, and does not
    // claim the node runs.
    @Test
    fun aRemovalThatFailsOtherwiseSaysSoAndKeepsTheNode() {
        File(tailscaleRestoreDirectory(office).apply { mkdirs() }, "stray").writeText("")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            menu("Office", R.string.delete)
            confirmRemoval()
            awaitSnackbar(scenario, R.string.tailscale_remove_failed)
            assertNotNull(ProfileDatabase.proxyDao.getById(office))
        }
    }

    // Leaving the screen after the confirmation does not stop the removal: the service's second answer is held until
    // the screen is gone, then let through.
    @Test
    fun aConfirmedRemovalFinishesAfterTheScreenIsLeft() {
        val asked = AtomicInteger()
        val second = CountDownLatch(1)
        // A stopped service that answers at once: the first check passes on its first ask, the second waits.
        val stopped = service(BaseService.State.Stopped, "[]")
        TailscaleFragment.binder = {
            if (asked.incrementAndGet() == 2) check(second.await(60, TimeUnit.SECONDS)) { "the second check was never let through" }
            stopped
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            menu("Office", R.string.delete)
            confirmRemoval()
            await("the second check") { asked.get() >= 2 }
            scenario.onActivity { it.show(Destination.Home) }
            await("the screen gone") {
                var gone = false
                scenario.onActivity { gone = it.supportFragmentManager.fragments.none { f -> f is TailscaleFragment } }
                gone
            }
            assertNotNull(ProfileDatabase.proxyDao.getById(office))
            second.countDown()
            await("the removal") { ProfileDatabase.proxyDao.getById(office) == null }
        }
    }

    // The editor's Delete takes the same path: refused while a core holds the node, with the editor still open; done
    // once it is let go.
    @Test
    fun theEditorsDeleteKeepsARunningNode() {
        ActivityScenario.launch<TailscaleSettingsActivity>(Intent(context, TailscaleSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, office)).use { editor ->
            val activity = activityOf(editor)
            await("the stored node") { menuItemVisible(editor, R.id.action_delete) }
            acquireTailscaleState(listOf(office)).use {
                chooseDelete(editor)
                confirmRemoval()
                await("the refusal") {
                    var said: String? = null
                    editor.onActivity { said = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
                    said == context.getString(R.string.tailscale_node_in_use)
                }
                assertFalse(activity.isFinishing)
                assertNotNull(ProfileDatabase.proxyDao.getById(office))
            }
            chooseDelete(editor)
            confirmRemoval()
            await("the removal") { ProfileDatabase.proxyDao.getById(office) == null }
            await("the editor closed") { activity.isFinishing || activity.isDestroyed }
        }
    }

    private fun <A : android.app.Activity> activityOf(scenario: ActivityScenario<A>): A {
        lateinit var activity: A
        scenario.onActivity { activity = it }
        return activity
    }

    // The editor's menu item Delete, as a tap on it in the bar's menu.
    private fun chooseDelete(scenario: ActivityScenario<TailscaleSettingsActivity>) = scenario.onActivity { activity ->
        val menu = PopupMenu(activity, activity.window.decorView).menu
        activity.onCreateOptionsMenu(menu)
        activity.onOptionsItemSelected(menu.findItem(R.id.action_delete))
    }

    private fun menuItemVisible(scenario: ActivityScenario<TailscaleSettingsActivity>, id: Int): Boolean {
        var visible = false
        scenario.onActivity { activity ->
            val menu = PopupMenu(activity, activity.window.decorView).menu
            activity.onCreateOptionsMenu(menu)
            visible = menu.findItem(id)?.isVisible == true
        }
        return visible
    }

    // A restore while the confirmation is open puts another identity under the node's id: the confirmation removes nothing.
    @Test
    fun aConfirmationRemovesNothingAfterARestoreReplacedTheNode() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            menu("Office", R.string.delete)
            await("the confirmation") { dialog(R.string.delete_confirm_prompt).isNotEmpty() }
            assertEquals(1, ProfileDatabase.proxyDao.setTailscaleMarker(office, "restored identity"))
            confirmRemoval()
            awaitSnackbar(scenario, R.string.tailscale_changed_meanwhile)
            assertEquals("restored identity", ProfileDatabase.proxyDao.getById(office)?.uuid)
        }
    }

    // A restore while the confirmation is open puts a SOCKS profile under the node's id: the confirmation removes nothing.
    @Test
    fun aConfirmationRemovesNothingAfterAnotherKindOfProfileTookTheId() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            menu("Office", R.string.delete)
            await("the confirmation") { dialog(R.string.delete_confirm_prompt).isNotEmpty() }
            ProfileDatabase.proxyDao.deleteById(office)
            ProfileDatabase.proxyDao.addProxy(ProxyEntity(id = office, groupId = group, userOrder = 1L).putBean(SOCKSBean().applyDefaultValues().apply { name = "Restored proxy" }))
            confirmRemoval()
            awaitSnackbar(scenario, R.string.tailscale_changed_meanwhile)
            assertEquals(ProxyEntity.TYPE_SOCKS, ProfileDatabase.proxyDao.getById(office)?.type)
        }
    }

    // Another node restored under the id while the editor is open, then the editor recreated (a rotation): it keeps the
    // node it loaded, so Delete and Save both refuse and the restored node stays as it is.
    @Test
    fun theEditorKeepsItsNodeAcrossARestoreAndARecreation() {
        ActivityScenario.launch<TailscaleSettingsActivity>(Intent(context, TailscaleSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, office)).use { editor ->
            await("the stored node") { menuItemVisible(editor, R.id.action_delete) }
            assertEquals(1, ProfileDatabase.proxyDao.setTailscaleMarker(office, "restored identity"))
            editor.recreate()
            await("the stored node again") { menuItemVisible(editor, R.id.action_delete) }
            val activity = activityOf(editor)
            chooseDelete(editor)
            confirmRemoval()
            await("the refusal") {
                var said: String? = null
                editor.onActivity { said = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
                said == context.getString(R.string.tailscale_changed_meanwhile)
            }
            assertEquals("restored identity", ProfileDatabase.proxyDao.getById(office)?.uuid)
            val before = ProfileDatabase.proxyDao.getById(office)!!.tailscaleBean
            // Save: refused, the editor stays open, the restored node is unchanged.
            runBlocking { activity.saveAndExit() }
            SystemClock.sleep(1_500)
            assertFalse(activity.isFinishing)
            assertEquals(before, ProfileDatabase.proxyDao.getById(office)!!.tailscaleBean)
            assertEquals("restored identity", ProfileDatabase.proxyDao.getById(office)?.uuid)
        }
    }

    // Reset identity in the editor, then an edited draft saved: the save reaches the node under its new marker, also
    // when the editor was recreated (a rotation) between the reset and the save.
    @Test
    fun anEditedDraftSavesAfterAResetIdentity() {
        for (recreate in listOf(false, true)) {
            ActivityScenario.launch<TailscaleSettingsActivity>(Intent(context, TailscaleSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, office)).use { editor ->
                await("the stored node") { menuItemVisible(editor, R.id.action_delete) }
                val before = ProfileDatabase.proxyDao.getById(office)!!.uuid
                resetIdentity(editor)
                await("the new identity") { ProfileDatabase.proxyDao.getById(office)!!.uuid != before }
                val marker = ProfileDatabase.proxyDao.getById(office)!!.uuid
                await("the editor on the new identity") {
                    var seen: String? = null
                    editor.onActivity { seen = it.tailscaleTarget?.marker }
                    seen == marker
                }
                if (recreate) {
                    editor.recreate()
                    await("the stored node again") { menuItemVisible(editor, R.id.action_delete) }
                }
                val hostname = "edited-${if (recreate) "recreated" else "same"}"
                DataStore.profileCacheStore.putString("hostname", hostname)
                val activity = activityOf(editor)
                runBlocking { activity.saveAndExit() }
                await("the saved draft") { ProfileDatabase.proxyDao.getById(office)!!.tailscaleBean!!.hostname == hostname }
                await("the editor closed") { activity.isFinishing || activity.isDestroyed }
            }
        }
    }

    // An edited draft, then Reset identity held before it touches the node, and the editor recreated (a rotation) while
    // it is held: once it goes through, the recreated editor has the node's new marker and saves the draft into it.
    @Test
    fun aResetUnderWayAcrossARecreationLeavesTheDraftSavable() {
        val bundledReset = TailscaleEditorViewModel.reset
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        TailscaleEditorViewModel.reset = {
            entered.countDown()
            check(gate.await(60, TimeUnit.SECONDS)) { "the reset was never let through" }
            bundledReset(it)
        }
        try {
            ActivityScenario.launch<TailscaleSettingsActivity>(Intent(context, TailscaleSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, office)).use { editor ->
                await("the stored node") { menuItemVisible(editor, R.id.action_delete) }
                val before = ProfileDatabase.proxyDao.getById(office)!!.uuid
                DataStore.profileCacheStore.putString("hostname", "edited-during-reset")
                resetIdentity(editor)
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                editor.recreate()
                await("the stored node again") { menuItemVisible(editor, R.id.action_delete) }
                gate.countDown()
                await("the new identity") { ProfileDatabase.proxyDao.getById(office)!!.uuid != before }
                val marker = ProfileDatabase.proxyDao.getById(office)!!.uuid
                await("the editor on the new identity") {
                    var seen: String? = null
                    editor.onActivity { seen = it.tailscaleTarget?.marker }
                    seen == marker
                }
                val activity = activityOf(editor)
                runBlocking { activity.saveAndExit() }
                await("the saved draft") { ProfileDatabase.proxyDao.getById(office)!!.tailscaleBean!!.hostname == "edited-during-reset" }
                await("the editor closed") { activity.isFinishing || activity.isDestroyed }
            }
        } finally {
            gate.countDown()
            TailscaleEditorViewModel.reset = bundledReset
        }
    }

    // A confirmed Delete held before it touches the node, and the editor recreated (a rotation) while it is held: once
    // it goes through, the row is gone and the recreated editor closes.
    @Test
    fun aDeletionUnderWayAcrossARecreationClosesTheRecreatedEditor() {
        val bundledDelete = TailscaleEditorViewModel.delete
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        TailscaleEditorViewModel.delete = {
            entered.countDown()
            check(gate.await(60, TimeUnit.SECONDS)) { "the deletion was never let through" }
            bundledDelete(it)
        }
        try {
            ActivityScenario.launch<TailscaleSettingsActivity>(Intent(context, TailscaleSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, office)).use { editor ->
                await("the stored node") { menuItemVisible(editor, R.id.action_delete) }
                chooseDelete(editor)
                confirmRemoval()
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                editor.recreate()
                val recreated = activityOf(editor)
                assertNotNull(ProfileDatabase.proxyDao.getById(office))
                gate.countDown()
                await("the removal") { ProfileDatabase.proxyDao.getById(office) == null }
                await("the recreated editor closed") { recreated.isFinishing || recreated.isDestroyed }
            }
        } finally {
            gate.countDown()
            TailscaleEditorViewModel.delete = bundledDelete
        }
    }

    // A confirmed Delete held before it touches the node, and the editor closed while it is held: once it goes through,
    // the row is gone and the steps after it ran to their end, the node's state pruned last.
    @Test
    fun aConfirmedDeletionFinishesAfterTheEditorIsClosed() {
        val bundledDelete = TailscaleEditorViewModel.delete
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val state = tailscaleStateFile(office).apply { mkdirs() }
        File(state, "tailscaled.state").writeText("fictional")
        TailscaleEditorViewModel.delete = {
            entered.countDown()
            check(gate.await(60, TimeUnit.SECONDS)) { "the deletion was never let through" }
            bundledDelete(it)
        }
        try {
            ActivityScenario.launch<TailscaleSettingsActivity>(Intent(context, TailscaleSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, office)).use { editor ->
                await("the stored node") { menuItemVisible(editor, R.id.action_delete) }
                val activity = activityOf(editor)
                chooseDelete(editor)
                confirmRemoval()
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                instrumentation.runOnMainSync { activity.finish() }
                await("the editor gone") { activity.isDestroyed }
                assertNotNull(ProfileDatabase.proxyDao.getById(office))
                gate.countDown()
                await("the removal") { ProfileDatabase.proxyDao.getById(office) == null }
                await("the node's state pruned") { !state.exists() }
            }
        } finally {
            gate.countDown()
            TailscaleEditorViewModel.delete = bundledDelete
            state.deleteRecursively()
        }
    }

    // A stale editor: another node was restored under the id after the editor loaded its own. Its Reset identity
    // refuses and changes nothing.
    @Test
    fun aStaleEditorsResetLeavesAReplacementAsItIs() {
        ActivityScenario.launch<TailscaleSettingsActivity>(Intent(context, TailscaleSettingsActivity::class.java).putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, office)).use { editor ->
            await("the stored node") { menuItemVisible(editor, R.id.action_delete) }
            assertEquals(1, ProfileDatabase.proxyDao.setTailscaleMarker(office, "restored identity"))
            val restored = ProfileDatabase.proxyDao.getById(office)!!.tailscaleBean
            val bundledReset = TailscaleEditorViewModel.reset
            var refusal: Throwable? = null
            TailscaleEditorViewModel.reset = { node -> runCatching { bundledReset(node) }.onFailure { refusal = it }.getOrThrow() }
            try {
                resetIdentity(editor)
                // The reset has ended, refused as a change under the id.
                await("the refusal") { refusal?.message?.contains("tailscale:conflict") == true }
            } finally {
                TailscaleEditorViewModel.reset = bundledReset
            }
            assertEquals("restored identity", ProfileDatabase.proxyDao.getById(office)?.uuid)
            assertEquals(restored, ProfileDatabase.proxyDao.getById(office)!!.tailscaleBean)
        }
    }

    // Taps the editor's Reset identity and confirms it.
    private fun resetIdentity(editor: ActivityScenario<TailscaleSettingsActivity>) {
        editor.onActivity { it.child.findPreference<Preference>("resetIdentity")!!.performClick() }
        await("the reset question") { dialog(R.string.tailscale_reset_identity).isNotEmpty() }
        instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    // A service in [state] that runs the nodes [running] (a JSON array of ids).
    private fun service(state: BaseService.State, running: String) = Proxy.newProxyInstance(INekoBoxService::class.java.classLoader, arrayOf(INekoBoxService::class.java)) { _, method, _ ->
        when (method.name) {
            "getState" -> state.ordinal
            "runningTailscaleProfiles" -> running
            else -> error("Unexpected service call: ${method.name}")
        }
    } as INekoBoxService

    private fun dialog(text: Int) = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(context.getString(text)).orEmpty()

    private fun confirmRemoval() {
        await("the confirmation") { dialog(R.string.delete_confirm_prompt).isNotEmpty() }
        instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    // Read while it shows: a snackbar goes away on its own.
    private fun awaitSnackbar(scenario: ActivityScenario<MainActivity>, text: Int) = await("the snackbar") {
        var said: String? = null
        scenario.onActivity { said = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
        said == context.getString(text)
    }

    @Test
    fun addOpensAnEmptyEditor() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            val editor = started { compose.onNodeWithContentDescription(context.getString(R.string.tailscale_add_node)).performClick() }
            assertEquals(TailscaleSettingsActivity::class.java.name, editor?.component?.className)
            assertFalse(editor!!.hasExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID))
        }
    }

    private fun open(scenario: ActivityScenario<MainActivity>) {
        settle()
        runBlocking { ApiUi.navigate("tailscale") }
        settle()
        scenario.onActivity { assertTrue(it.currentScreen() is TailscaleFragment) }
        compose.waitUntil(20_000) { compose.onAllNodes(hasText("Office") and hasAnyAncestor(hasTestTag(TAILSCALE_CARD)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun card(name: String) = compose.onNode(hasTestTag(TAILSCALE_CARD) and hasAnyDescendant(hasText(name)), useUnmergedTree = true)

    private fun onCard(name: String, matcher: SemanticsMatcher) = compose.onNode(matcher and hasAnyAncestor(hasTestTag(TAILSCALE_CARD) and hasAnyDescendant(hasText(name))), useUnmergedTree = true)

    // Opens the card's ⋮ menu and picks [item].
    private fun menu(name: String, item: Int) {
        onCard(name, hasContentDescription(context.getString(R.string.more_options))).performClick()
        compose.onNodeWithText(context.getString(item)).performClick()
        compose.waitForIdle()
    }

    // The intent of the first activity [act] starts, which the test answers instead of starting it; null for none.
    private fun started(act: () -> Unit): Intent? {
        var intent: Intent? = null
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(started: Intent): Instrumentation.ActivityResult? {
                if (started.component?.packageName != context.packageName) return null
                if (intent == null) intent = started
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            act()
            settle()
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        return intent
    }

    private fun settle() {
        // The rule's clock drives Compose: the shell shows a screen once it has caught up.
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_200)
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
