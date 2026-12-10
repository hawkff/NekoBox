package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Action
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Kind
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ui.compose.APP_BAR
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
import java.util.UUID
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Rule as NetworkRule

/**
 * Network automation in Compose, opened by the local API as `automation`: Add builds a rule through its chain of
 * choices (a named Wi-Fi network, a specific profile), the list follows rules stored elsewhere, and the delete button
 * and a swipe each remove the rule they were shown for.
 */
@RunWith(AndroidJUnit4::class)
class NetworkAutomationDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // This run's own names; the rules as they were.
    private val run = UUID.randomUUID().toString().substring(0, 8)
    private var saved: String? = null
    private var group = 0L
    private var profile = 0L

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        saved = DataStore.configurationStore.getString(Key.NETWORK_AUTOMATION_RULES)
        NetworkAutomation.saveRules(emptyList())
        group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Automation test $run", userOrder = 1_000_000L))
        profile = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group).putBean(
                SOCKSBean().apply {
                    serverAddress = "192.0.2.20"
                    name = "Office $run"
                    initializeDefaultValues()
                },
            ),
        )
    }

    @After
    fun tearDown() {
        DataStore.configurationStore.putString(Key.NETWORK_AUTOMATION_RULES, saved)
        NetworkAutomation.onRulesChanged(context)
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun choose(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(isDialog())).performClick()

    private fun row(title: String) = hasTestTag(NetworkAutomationActivity.NETWORK_RULE) and hasText(title, substring = true)

    private fun awaitRow(title: String, present: Boolean = true) {
        try {
            // The explanation above the rules can push them below the fold: the list scrolls to the rule, if it is there.
            compose.waitUntil(10_000) { runCatching { compose.onNodeWithTag(NetworkAutomationActivity.NETWORK_RULES).performScrollToNode(row(title)) }.isSuccess == present }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("$title present=$present; stored ${NetworkAutomation.rules()} in:\n" + compose.onAllNodes(isRoot()).printToString(maxDepth = Int.MAX_VALUE), e)
        }
    }

    private fun add() = compose.onNode(hasContentDescription(text(R.string.network_rule_add)) and hasAnyAncestor(hasTestTag(APP_BAR) or hasTestTag(GLASS_BAR))).performClick()

    @Test
    fun rulesAreAddedFollowedAndRemoved() {
        ActivityScenario.launch(MainActivity::class.java).use {
            SystemClock.sleep(1_500)
            runBlocking { ApiUi.navigate("automation") }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(NetworkAutomationActivity.NETWORK_RULES)).fetchSemanticsNodes().isNotEmpty() }

            // A named Wi-Fi network that disconnects.
            add()
            choose(text(R.string.network_rule_ssid))
            compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement(" Cafe $run ")
            choose(text(android.R.string.ok))
            choose(text(R.string.network_rule_disconnect))
            awaitRow(text(R.string.network_rule_wifi_named, "Cafe $run"))

            // Mobile data, with a specific profile picked in the profile list.
            add()
            choose(text(R.string.network_rule_mobile))
            withPickedProfile { choose(text(R.string.network_rule_connect_profile)) }
            awaitRow(text(R.string.network_rule_connect_named, "Office $run"))
            assertEquals(listOf(NetworkRule(Kind.SSID, "Cafe $run", Action.DISCONNECT), NetworkRule(Kind.MOBILE, "", Action.CONNECT, profile)), NetworkAutomation.rules())

            // A rule stored elsewhere, as a restore brings it, shows up.
            NetworkAutomation.saveRules(NetworkAutomation.rules() + NetworkRule(Kind.ETHERNET, "", Action.DISCONNECT))
            awaitRow(text(R.string.network_rule_ethernet))

            // The delete button removes its own rule; a swipe toward the start removes another.
            compose.onNode(hasContentDescription(text(R.string.delete)) and hasAnyAncestor(row(text(R.string.network_rule_wifi_named, "Cafe $run")))).performClick()
            awaitRow(text(R.string.network_rule_wifi_named, "Cafe $run"), present = false)
            compose.onNode(row(text(R.string.network_rule_ethernet))).performTouchInput { swipeLeft() }
            awaitRow(text(R.string.network_rule_ethernet), present = false)
            assertEquals(listOf(NetworkRule(Kind.MOBILE, "", Action.CONNECT, profile)), NetworkAutomation.rules())
        }
    }

    // The profile list answers with this run's profile.
    private fun withPickedProfile(pick: () -> Unit) {
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent) = if (intent.component?.className == ProfileSelectActivity::class.java.name) {
                Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, profile))
            } else {
                null
            }
        }
        instrumentation.addMonitor(picker)
        try {
            pick()
            instrumentation.waitForIdleSync()
            SystemClock.sleep(1_000)
        } finally {
            instrumentation.removeMonitor(picker)
        }
    }
}
