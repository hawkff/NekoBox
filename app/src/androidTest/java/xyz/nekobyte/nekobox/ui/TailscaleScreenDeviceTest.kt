package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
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
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.profile.ProfileSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.TailscaleSettingsActivity

/**
 * The Tailscale screen in Compose: one card per node with its control server and exit node, a tap opens its Status,
 * ⋮ edits or removes it (never the running node), Add opens an empty editor, and the local API opens it as `tailscale`.
 */
@RunWith(AndroidJUnit4::class)
class TailscaleScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var group = 0L
    private var office = 0L
    private var savedState = BaseService.State.Idle
    private var savedCurrent = 0L

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedState = DataStore.serviceState
        savedCurrent = DataStore.currentProfile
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
        DataStore.serviceState = savedState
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
    fun theMenuEditsAndRemovesANodeButNotTheRunningOne() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            // The running node: a snackbar says why, and no editor opens.
            DataStore.serviceState = BaseService.State.Connected
            DataStore.currentProfile = office
            assertNull(
                started {
                    menu("Office", R.string.edit)
                    // Read while it shows: a snackbar goes away on its own.
                    await("the refusal") {
                        var said: String? = null
                        scenario.onActivity { said = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
                        said == context.getString(R.string.tailscale_node_in_use)
                    }
                },
            )
            DataStore.serviceState = BaseService.State.Idle

            val editor = started { menu("Office", R.string.edit) }
            assertEquals(TailscaleSettingsActivity::class.java.name, editor?.component?.className)
            assertEquals(office, editor?.getLongExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, 0L))

            menu("Office", R.string.delete)
            await("the confirmation") { instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(context.getString(R.string.delete_confirm_prompt))?.isNotEmpty() == true }
            instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
            await("the removal") { ProfileDatabase.proxyDao.getById(office) == null }
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("Office") and hasAnyAncestor(hasTestTag(TAILSCALE_CARD)), useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            assertFalse(ProfileDatabase.proxyDao.getByGroup(group).isEmpty())
        }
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
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_200)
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
