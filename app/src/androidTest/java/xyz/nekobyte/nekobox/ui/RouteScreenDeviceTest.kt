package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.ui.compose.APP_BAR
import xyz.nekobyte.nekobox.ui.compose.EDITOR_FORM
import xyz.nekobyte.nekobox.ui.compose.EDITOR_MORE
import xyz.nekobyte.nekobox.ui.compose.EDITOR_SENTENCE
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
import xyz.nekobyte.nekobox.ui.compose.Highlighted
import java.io.File
import java.util.UUID

/**
 * The Routing screen says where traffic goes with the core's own matching, and says it again when a setting it reads
 * changes; Global mode and Split tunneling lead it, a rule dragged to an end carries the list along, a screen reader
 * moves and removes rules through actions, its options are a page of it that the Settings search opens,
 * and the local API opens it, its routing profiles and its rule sets. The editor makes the rule it shows and asks
 * before dropping changes; Routing profiles switch, and Rule sets remove an imported file.
 */
@RunWith(AndroidJUnit4::class)
class RouteScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // Each run's fixtures have names of their own: rules a profile switch writes anew get new ids, so the names alone
    // tell the test's rules from any others, those of an earlier run too.
    private val run = UUID.randomUUID().toString().substring(0, 8)
    private val names = listOf("sites", "port", "made", "off", "protocol", "theirs").map { "Route test $it $run" }
    private val dragged = (1..20).map { "Route test far $it $run" }
    private var savedGlobalMode = false
    private var savedProxyApps = false
    private var savedBypass = true
    private var savedIndividual = ""

    @Before
    fun rules() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedGlobalMode = DataStore.globalMode
        savedProxyApps = DataStore.proxyApps
        savedBypass = DataStore.bypass
        savedIndividual = DataStore.individual
        DataStore.globalMode = false
        runBlocking {
            ProfileManager.getRules()
            ProfileManager.createRule(RuleEntity(name = names[0], enabled = true, domains = "domain:example.org", outbound = -2))
            ProfileManager.createRule(RuleEntity(name = names[1], enabled = true, port = "8443", outbound = -1))
            ProfileManager.createRule(RuleEntity(name = names[3], enabled = false, domains = "domain:example.com", outbound = -1))
            ProfileManager.createRule(RuleEntity(name = names[4], enabled = false, domains = "example.edu", protocol = "tls", outbound = -2))
        }
    }

    @After
    fun clean() = runBlocking {
        DataStore.globalMode = savedGlobalMode
        DataStore.proxyApps = savedProxyApps
        DataStore.bypass = savedBypass
        DataStore.individual = savedIndividual
        ProfileDatabase.rulesDao.allRules().filter { it.name in names || it.name in dragged }.forEach { ProfileManager.deleteRule(it.id) }
    }

    @Test
    fun theTesterNamesTheRuleThatCatchesItAndTheRowSaysSo() = routing {
        val position = ProfileDatabase.rulesDao.allRules().indexOfFirst { it.name == names[0] } + 1

        ask("www.example.org")
        assertEquals(context.getString(R.string.route_block), text(ROUTE_ANSWER_DESTINATION))
        assertEquals(context.getString(R.string.route_answer_rule, position, names[0]), text(ROUTE_ANSWER_BY))
        // The answer brings its rule into view; the row says that it catches it.
        compose.onNodeWithTag(ROUTE_ANSWER).assert(hasClickAction()).performClick()
        compose.waitUntil(5_000) { runCatching { rule(names[0]).assertIsDisplayed() }.isSuccess }
        val spoken = rule(names[0]).description()
        assertTrue(spoken, spoken.endsWith(context.getString(R.string.route_verdict_catches)))

        ask("203.0.113.7:8443")
        assertEquals(context.getString(R.string.route_bypass), text(ROUTE_ANSWER_DESTINATION))
        // Without a port both earlier rules might catch an address first: one line counts them, the rows say how.
        ask("203.0.113.7")
        // That line leads; the last says it is a preview of the saved settings.
        assertEquals(context.resources.getQuantityString(R.plurals.route_answer_doubts, 2, 2) + "\n" + context.getString(R.string.route_answer_preview), text(ROUTE_ANSWER_NOTES))

        // An off rule says Off, and is heard as off.
        ask("")
        compose.onNodeWithTag(ROUTE_LIST).performScrollToNode(ruleMatcher(names[3]))
        val off = rule(names[3]).assertIsDisplayed().description()
        assertTrue(off, off.contains(context.getString(R.string.route_rule_off)))

        // Not a site or an address: an app, by the name the launcher shows.
        val label = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        ask(label)
        // After the line about earlier rules that might catch it first, when there are any.
        assertTrue(text(ROUTE_ANSWER_NOTES).contains(context.getString(R.string.route_test_app, label)))
        // A package name reads like a site, but an installed app's means the app.
        ask(context.packageName)
        // After the line about earlier rules that might catch it first, when there are any.
        assertTrue(text(ROUTE_ANSWER_NOTES).contains(context.getString(R.string.route_test_app, label)))
    }

    @Test
    fun aSubscriptionsRulesHaveATabThatPutsThemInUseAndMyRulesTakesThemBack() {
        val before = RoutingProfiles.list().map { it.id }.toSet()
        val (group, provider) = runBlocking {
            val group = GroupManager.createGroup(ProxyGroup(name = "Route test provider $run"))
            val rules = JSONArray().put(BackupFormatV2.encodeRule(RuleEntity(name = names[5], enabled = true, domains = "domain:example.net", outbound = -2)))
            group to RoutingProfiles.store(RoutingProfiles.Profile(0L, "Route test provider $run", JSONObject().put("rules", rules), RoutingProfiles.subscriptionSource(group.id)))
        }
        try {
            routing {
                // My rules are in use: they open first and change as before.
                tab(context.getString(R.string.route_rules_mine)).assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
                compose.onNodeWithTag(ROUTE_NOTICE).assertDoesNotExist()
                tab(group.displayName()).performClick()
                settle()

                // The subscription's rules read only, with the switch to them in place of the tester.
                assertEquals(context.getString(R.string.route_rules_from_unused, group.displayName()), text(ROUTE_NOTICE_TEXT))
                assertEquals(context.getString(R.string.route_rules_server, group.displayName()), text(ROUTE_SERVER_NOTE))
                compose.onNodeWithTag(ROUTE_PROBE).assertDoesNotExist()
                compose.onNodeWithText(context.getString(R.string.route_add)).assertDoesNotExist()
                // A rule that can't be edited still opens, to read, and offers no moves.
                compose.onNodeWithTag(ROUTE_LIST).performScrollToNode(ruleMatcher(names[5]))
                val theirs = rule(names[5]).assert(hasClickAction()).fetchSemanticsNode()
                assertTrue(theirs.config.getOrNull(SemanticsActions.CustomActions).isNullOrEmpty())
                useRules()

                assertEquals(provider.id, RoutingProfiles.activeId)
                assertEquals(context.getString(R.string.route_rules_from_used, group.displayName()), text(ROUTE_NOTICE_TEXT))
                // The tester checks the rules in use.
                ask("www.example.net")
                assertEquals(context.getString(R.string.route_block), text(ROUTE_ANSWER_DESTINATION))
                ask("")

                tab(context.getString(R.string.route_rules_mine)).performClick()
                settle()
                assertEquals(context.getString(R.string.route_rules_mine_unused, group.displayName()), text(ROUTE_NOTICE_TEXT))
                compose.onNodeWithTag(ROUTE_SERVER_NOTE, useUnmergedTree = true).assertDoesNotExist()
                useRules()

                assertEquals(RoutingProfiles.ownProfile()?.id, RoutingProfiles.activeId)
                assertTrue(ProfileDatabase.rulesDao.allRules().any { it.name == names[0] })
                compose.onNodeWithTag(ROUTE_NOTICE).assertDoesNotExist()
            }
        } finally {
            runBlocking {
                if (RoutingProfiles.activeId == provider.id) RoutingProfiles.switchToOwn()
                GroupManager.deleteGroup(group.id)
                RoutingProfiles.list().filter { it.id !in before }.forEach { RoutingProfiles.delete(it.id) }
            }
        }
    }

    // Switching to a profile that saved settings, from Routing profiles, asks first: nothing changes while asked or after
    // Cancel; Switch brings back its rules, DNS, split tunneling and routing options.
    @Test
    fun switchingToAProfileThatRestoresSettingsAsksFirst() = withSavedSetupInUseOfASubscription { saved, provider, original ->
        val changed = profileSettings()
        ActivityScenario.launch(RoutingProfilesActivity::class.java).use {
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(ROUTING_PROFILE)).fetchSemanticsNodes().isNotEmpty() }
            val row = hasTestTag(ROUTING_PROFILE) and hasText(saved.name)
            compose.onNodeWithTag(ROUTING_PROFILES_LIST).performScrollToNode(row)
            // The row says so before any tap.
            compose.onNode(row).assert(hasText(context.getString(R.string.routing_profile_restores_all), substring = true))
            fun askToSwitch() {
                compose.onNode(row).performClick()
                compose.onNodeWithText(context.getString(R.string.routing_profile_switch)).performClick()
                await("the question") { instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("android:id/button2")?.isNotEmpty() == true }
            }
            askToSwitch()
            assertSubscriptionInUse(provider, changed)
            clickDialogButton("android:id/button2")
            settle()
            assertSubscriptionInUse(provider, changed)
            askToSwitch()
            clickDialogButton("android:id/button1")
            await("the switch", 10_000) { RoutingProfiles.activeId == saved.id }
            assertEquals(original, profileSettings())
            assertTrue(ProfileDatabase.rulesDao.allRules().any { it.name == names[0] })
        }
    }

    // Back to My rules from a subscription's, when My rules are a profile that saved settings: asked first, also after the
    // screen is recreated with the question open; Cancel changes nothing, and the answer brings everything back.
    @Test
    fun goingBackToMyRulesThatRestoreSettingsAsksFirst() = withSavedSetupInUseOfASubscription { saved, provider, original ->
        val changed = profileSettings()
        val question = hasText(context.getString(R.string.route_rules_mine_restore_message, saved.name))
        fun askToGoBack() {
            tab(context.getString(R.string.route_rules_mine)).performClick()
            settle()
            compose.onNode(hasText(context.getString(R.string.route_rules_use)) and hasClickAction() and hasAnyAncestor(hasTestTag(ROUTE_NOTICE))).performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(question).fetchSemanticsNodes().isNotEmpty() }
        }
        routing { scenario ->
            askToGoBack()
            assertSubscriptionInUse(provider, changed)
            scenario.recreate()
            settle()
            compose.onNode(question).assertIsDisplayed()
            assertSubscriptionInUse(provider, changed)
            compose.onNode(hasText(context.getString(android.R.string.cancel)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            settle()
            compose.onNode(question).assertDoesNotExist()
            assertSubscriptionInUse(provider, changed)
            askToGoBack()
            compose.onNode(hasText(context.getString(R.string.route_rules_use)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            await("the switch", 10_000) { RoutingProfiles.activeId == saved.id }
            assertEquals(original, profileSettings())
            assertTrue(ProfileDatabase.rulesDao.allRules().any { it.name == names[0] })
        }
    }

    // What a routing profile's settings cover, one of each kind: DNS, split tunneling and a routing option.
    private fun profileSettings(): List<Any> = listOf(DataStore.remoteDns, DataStore.proxyApps, DataStore.bypassLan)

    private fun assertSubscriptionInUse(provider: RoutingProfiles.Profile, settings: List<Any>) {
        assertEquals(provider.id, RoutingProfiles.activeId)
        assertEquals(settings, profileSettings())
        assertEquals(listOf(names[5]), ProfileDatabase.rulesDao.allRules().map { it.name })
    }

    /**
     * The rules and settings as they are, saved as a profile of the user's; then a subscription's rules put in use and
     * every kind of profile setting changed. [block] gets the saved profile, the subscription's and the settings as saved.
     */
    private fun withSavedSetupInUseOfASubscription(block: (RoutingProfiles.Profile, RoutingProfiles.Profile, List<Any>) -> Unit) {
        val before = RoutingProfiles.list().map { it.id }.toSet()
        val original = profileSettings()
        val group = runBlocking { GroupManager.createGroup(ProxyGroup(name = "Route test provider $run")) }
        val rules = JSONArray().put(BackupFormatV2.encodeRule(RuleEntity(name = names[5], enabled = true, domains = "domain:example.net", outbound = -2)))
        val (saved, provider) = runBlocking {
            RoutingProfiles.saveLiveAs("Route test saved $run") to
                RoutingProfiles.store(RoutingProfiles.Profile(0L, "Route test provider $run", JSONObject().put("rules", rules), RoutingProfiles.subscriptionSource(group.id)))
        }
        try {
            runBlocking { RoutingProfiles.switchTo(provider.id) }
            DataStore.remoteDns = "https://changed-$run.example/dns-query"
            DataStore.proxyApps = !DataStore.proxyApps
            DataStore.bypassLan = !DataStore.bypassLan
            block(saved, provider, original)
        } finally {
            runBlocking {
                if (RoutingProfiles.activeId == provider.id) RoutingProfiles.switchTo(saved.id)
                DataStore.remoteDns = original[0] as String
                DataStore.proxyApps = original[1] as Boolean
                DataStore.bypassLan = original[2] as Boolean
                GroupManager.deleteGroup(group.id)
                RoutingProfiles.list().filter { it.id !in before }.forEach { RoutingProfiles.delete(it.id) }
            }
        }
    }

    // RowActions on rules: what a drag or a swipe does, as actions a screen reader offers on each rule it may change.
    @Test
    fun aScreenReaderMovesAndRemovesRulesWithoutDragging() = routing { scenario ->
        fun order() = ProfileDatabase.rulesDao.allRules().map { it.name }.filter { it in names }
        assertEquals(listOf(names[0], names[1], names[3], names[4]), order())
        compose.onNodeWithTag(ROUTE_LIST).performScrollToNode(ruleMatcher(names[0]))
        assertTrue(actions(names[0]).containsAll(listOf(context.getString(R.string.move_down), context.getString(R.string.delete))))
        // The rules made here are the last ones: the last has nowhere to go down to.
        compose.onNodeWithTag(ROUTE_LIST).performScrollToNode(ruleMatcher(names[4]))
        assertFalse(context.getString(R.string.move_down) in actions(names[4]))

        act(names[0], context.getString(R.string.move_down))
        await("the move") { order() == listOf(names[1], names[0], names[3], names[4]) }
        act(names[0], context.getString(R.string.move_up))
        await("the move back") { order() == listOf(names[0], names[1], names[3], names[4]) }

        compose.onNodeWithTag(ROUTE_LIST).performScrollToNode(ruleMatcher(names[4]))
        act(names[4], context.getString(R.string.delete))
        compose.waitUntil(5_000) { compose.onAllNodes(ruleMatcher(names[4])).fetchSemanticsNodes().isEmpty() }
        // Shown again while its Undo waits (the screen reads its rules on resume): the rule stays away.
        scenario.moveToState(Lifecycle.State.STARTED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        settle()
        assertTrue(compose.onAllNodes(ruleMatcher(names[4])).fetchSemanticsNodes().isEmpty())
        // Kept for Undo until the snackbar goes, then removed.
        await("the removal", 15_000) { names[4] !in order() }
    }

    @Test
    fun globalModeLeadsTheScreenAndTheTesterFollowsIt() {
        DataStore.proxyApps = false
        routing {
            val top = compose.onNodeWithTag(ROUTE_TRAFFIC)
            // The truthful copy: the rules are skipped, the rest still applies.
            compose.onNode(hasText(context.getString(R.string.global_mode_summary)) and hasAnyAncestor(hasTestTag(ROUTE_TRAFFIC)), useUnmergedTree = true).assertExists()
            top.assertIsDisplayed()
            // Split tunneling is a row of Settings, not of this screen.
            compose.onNode(hasText(context.getString(R.string.split_tunneling)), useUnmergedTree = true).assertDoesNotExist()

            ask("www.example.org")
            assertEquals(context.getString(R.string.route_block), text(ROUTE_ANSWER_DESTINATION))
            globalMode().performClick()
            settle()
            assertTrue(DataStore.globalMode)
            globalMode().assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, androidx.compose.ui.state.ToggleableState.On))
            compose.waitUntil(10_000) { textOrNull(ROUTE_ANSWER_BY) == context.getString(R.string.route_answer_global) }
            assertEquals(context.getString(R.string.route_proxy), text(ROUTE_ANSWER_DESTINATION))
            globalMode().performClick()
            settle()
            assertFalse(DataStore.globalMode)
            compose.waitUntil(10_000) { textOrNull(ROUTE_ANSWER_DESTINATION) == context.getString(R.string.route_block) }
        }
    }

    // A rule held at the bottom while dragged carries the list along, past rules that were out of view, to the end.
    @Test
    fun aRuleHeldAtTheEdgeWhileDraggedScrollsTheListOnToTheEnd() {
        runBlocking { dragged.forEachIndexed { i, name -> ProfileManager.createRule(RuleEntity(name = name, enabled = true, port = "${10_000 + i}", outbound = -1)) } }
        fun order() = ProfileDatabase.rulesDao.allRules().map { it.name }.filter { it in names || it in dragged }
        routing {
            val list = compose.onNodeWithTag(ROUTE_LIST)
            list.performScrollToNode(ruleMatcher(names[0]))
            settle()
            assertTrue(compose.onAllNodes(ruleMatcher(dragged.last())).fetchSemanticsNodes().isEmpty())
            val listBottom = list.fetchSemanticsNode().boundsInRoot.bottom
            val rule = rule(names[0])
            val top = rule.fetchSemanticsNode().boundsInRoot.top
            rule.performTouchInput {
                down(center)
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                // To the bottom of the list, and held there: no more moves until the list has scrolled to its end.
                moveTo(Offset(centerX, listBottom - top - 1f))
            }
            compose.waitForIdle()
            list.performTouchInput { up() }
            settle()
            await("the rule at the end") { order().last() == names[0] }
            assertEquals(listOf(names[1], names[3], names[4]) + dragged + names[0], order())
        }
    }

    // A finger that drags a rule past its neighbor and lifts at once, before the next frame: the rule stays where it went.
    @Test
    fun aRuleDroppedRightAfterPassingItsNeighborStaysThere() = routing {
        fun order() = ProfileDatabase.rulesDao.allRules().map { it.name }.filter { it in names }
        // The rule at the top of the list's view, its neighbor well clear of the bottom edge, where a held rule scrolls it.
        compose.onNodeWithTag(ROUTE_LIST).performScrollToIndex(2 + ProfileDatabase.rulesDao.allRules().indexOfFirst { it.name == names[0] })
        settle()
        val by = rule(names[1]).fetchSemanticsNode().boundsInRoot.center.y - rule(names[0]).fetchSemanticsNode().boundsInRoot.center.y
        rule(names[0]).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(Offset(0f, by))
            up()
        }
        settle()
        await("the drop") { order() == listOf(names[1], names[0], names[3], names[4]) }
    }

    // The answer follows a setting the tester reads: here an app that split tunneling leaves out, with split tunneling
    // turned off and on again in Settings meanwhile. Split tunneling is the VPN's: in proxy only mode no app is left out.
    @Test
    fun theTesterAnswersAgainWhenSplitTunnelingChanges() {
        val mode = DataStore.serviceMode
        DataStore.serviceMode = Key.MODE_VPN
        DataStore.bypass = true
        DataStore.individual = context.packageName
        DataStore.proxyApps = true
        try {
            routing {
                val outside = context.getString(R.string.route_answer_app_outside)
                ask(context.packageName)
                assertEquals(outside, text(ROUTE_ANSWER_BY))
                DataStore.proxyApps = false
                compose.waitUntil(10_000) { !DataStore.proxyApps && textOrNull(ROUTE_ANSWER_BY).let { it != null && it != outside } }
                DataStore.proxyApps = true
                compose.waitUntil(10_000) { DataStore.proxyApps && textOrNull(ROUTE_ANSWER_BY) == outside }
            }
        } finally {
            DataStore.serviceMode = mode
        }
    }

    // Up and Back go options -> rules -> Settings -> Home; Settings' Routing row opens the rules, its search the options.
    @Test
    fun routingOptionsAreAPageOfRoutingAndTheSettingsSearchOpensThem() = routing { scenario ->
        val bypassLan = context.getString(R.string.route_opt_bypass_lan)
        // A labeled link above the rules, as Routing profiles is.
        compose.onNode(hasText(context.getString(R.string.routing_options)) and hasClickAction() and hasAnyAncestor(hasTestTag(ROUTE_LINKS))).performClick()
        settle()
        compose.onNode(hasText(bypassLan) and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).assertIsDisplayed()
        // Split tunneling is a row of Settings, not an option.
        compose.onNode(hasText(context.getString(R.string.split_tunneling)) and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).assertDoesNotExist()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        scenario.onActivity { assertTrue(it.currentScreen() is RouteFragment) }
        // The bar's button on the rules is Up, to Settings, not the drawer's.
        up()
        scenario.onActivity { assertEquals(listOf(Destination.Home, Destination.Settings), it.backStack.toList()) }

        // The options are no row of their own; Routing's row opens the rules, even after the options were left open.
        assertFalse(SettingsPages.hub(context).any { it.key == ROUTING_OPTIONS })
        scenario.onActivity { it.showRouting(options = true) }
        settle()
        compose.onNode(hasText(bypassLan) and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).assertIsDisplayed()
        scenario.onActivity { it.pop() }
        settle()
        compose.onNode(hasText(context.getString(R.string.menu_route)) and hasClickAction() and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).performClick()
        settle()
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()

        // Settings' search finds the options and opens them on Routing.
        scenario.onActivity { assertTrue(it.currentScreen() is SettingsFragment) }
        compose.onNodeWithContentDescription(context.getString(R.string.settings_search_hint)).performClick()
        compose.onNodeWithTag(SETTINGS_SEARCH).performTextInput(bypassLan)
        compose.waitForIdle()
        compose.onAllNodes(hasText(bypassLan) and hasClickAction() and hasAnyAncestor(hasTestTag(SETTINGS_LIST)))[0].performClick()
        val flashing = SemanticsMatcher.expectValue(Highlighted, true)
        compose.waitUntil(5_000) { compose.onAllNodes(flashing).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(flashing).assert(hasText(bypassLan)).assertIsDisplayed()
        scenario.onActivity { assertTrue(it.currentScreen() is RouteFragment) }
        // Back: the options, then the rules, then Settings, then Home.
        for (expected in listOf(listOf(Destination.Home, Destination.Settings, Destination.Routing), listOf(Destination.Home, Destination.Settings), listOf(Destination.Home))) {
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            settle()
            scenario.onActivity { assertEquals(expected, it.backStack.toList()) }
        }
    }

    private fun up() {
        compose.onNode(hasContentDescription(context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)) and (hasAnyAncestor(hasTestTag(APP_BAR)) or hasAnyAncestor(hasTestTag(GLASS_BAR)))).performClick()
        settle()
    }

    // Recreated (a theme change, or the process back after it died), Routing comes back as it was under Settings: the
    // options page open and the tester's text kept; Back then goes options -> rules -> Settings -> Home.
    @Test
    fun routingComesBackAsItWasAfterRecreation() = routing { scenario ->
        ask("www.example.org")
        scenario.onActivity { it.showRouting(options = true) }
        settle()
        scenario.recreate()
        settle()
        scenario.onActivity { assertEquals(listOf(Destination.Home, Destination.Settings, Destination.Routing), it.backStack.toList()) }
        compose.onNode(hasText(context.getString(R.string.route_opt_bypass_lan)) and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).assertIsDisplayed()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        compose.onNodeWithTag(ROUTE_PROBE).assert(hasText("www.example.org"))
        for (expected in listOf(listOf(Destination.Home, Destination.Settings), listOf(Destination.Home))) {
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            settle()
            scenario.onActivity { assertEquals(expected, it.backStack.toList()) }
        }
    }

    // The top says how the rules decide and links Routing profiles and Routing options by name; Add rule is in the bar.
    @Test
    fun theScreenSaysHowRulesDecideAndLinksItsProfiles() = routing {
        compose.onNodeWithTag(ROUTE_LIST).performScrollToIndex(0)
        compose.onNode(hasText(context.getString(R.string.route_intro)), useUnmergedTree = true).assertIsDisplayed()
        val bar = hasAnyAncestor(hasTestTag(APP_BAR)) or hasAnyAncestor(hasTestTag(GLASS_BAR))
        assertEquals(RouteSettingsActivity::class.java.name, started { compose.onNode(hasContentDescription(context.getString(R.string.route_add)) and bar).performClick() }?.component?.className)
        val profiles = hasText(context.getString(R.string.routing_profiles)) and hasClickAction() and hasAnyAncestor(hasTestTag(ROUTE_LINKS))
        assertEquals(RoutingProfilesActivity::class.java.name, started { compose.onNode(profiles).performClick() }?.component?.className)
    }

    @Test
    fun theLocalApiOpensRoutingItsProfilesAndItsRuleSets() = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        settle()
        runBlocking { ApiUi.navigate("routes") }
        settle()
        scenario.onActivity {
            assertTrue(it.currentScreen() is RouteFragment)
            // The name stays; the screen is Settings' now.
            assertEquals(listOf(Destination.Home, Destination.Settings, Destination.Routing), it.backStack.toList())
        }
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        assertEquals(RoutingProfilesActivity::class.java.name, started { runBlocking { ApiUi.navigate("routing") } }?.component?.className)
        assertEquals(AssetsActivity::class.java.name, started { runBlocking { ApiUi.navigate("assets") } }?.component?.className)
    }

    @Test
    fun theEditorMakesTheRuleItDescribes() {
        val intent = Intent(context, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_DOMAIN, "example.net")
        ActivityScenario.launch<RouteSettingsActivity>(intent).use {
            editorLoaded()
            // A rule without detected protocols, sources, rule DNS or custom JSON keeps them folded.
            field(R.string.route_editor_protocols).assertDoesNotExist()
            compose.onNodeWithTag(EDITOR_MORE).performScrollTo().performClick()
            settle()
            field(R.string.route_editor_protocols).assertExists()
            field(R.string.route_editor_name).performTextReplacement(names[2])
            compose.onNode(hasText(context.getString(R.string.route_block)) and hasClickAction() and hasAnyAncestor(hasTestTag(EDITOR_FORM))).performScrollTo().performClick()
            compose.onNodeWithTag(ROUTE_EDITOR_TRY).performTextReplacement("www.example.net")
            settle()
            assertEquals(context.getString(R.string.route_editor_sentence, "example.net", context.getString(R.string.route_block)), text(EDITOR_SENTENCE))
            assertEquals(context.getString(R.string.route_editor_try_catches), text(ROUTE_EDITOR_TRY_RESULT))
            compose.onNodeWithContentDescription(context.getString(R.string.route_editor_save)).performClick()
            settle()
        }
        val made = ProfileDatabase.rulesDao.allRules().single { it.name == names[2] }
        assertEquals("example.net", made.domains)
        assertEquals(-2L, made.outbound)
        assertTrue(made.enabled)
    }

    @Test
    fun aRuleShownToReadHasNoWayToChangeOrSaveIt() {
        val before = RoutingProfiles.list().map { it.id }.toSet()
        val label = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        val rule = RuleEntity(name = names[5], enabled = true, domains = "domain:example.net\ndomain:example.org", packages = setOf(context.packageName), outbound = -2)
        val rules = JSONArray().put(BackupFormatV2.encodeRule(RuleEntity(name = "Route test first $run", domains = "first.example"))).put(BackupFormatV2.encodeRule(rule))
        val provider = runBlocking { RoutingProfiles.store(RoutingProfiles.Profile(0L, "Route test provider $run", JSONObject().put("rules", rules), RoutingProfiles.subscriptionSource(Long.MAX_VALUE))) }
        // A set not in use gives the rule by its place in the set and its hash; a stale place still finds it.
        val intent = Intent(context, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_READ_ONLY, true)
            .putExtra(RouteSettingsActivity.EXTRA_RULE_SET, provider.id).putExtra(RouteSettingsActivity.EXTRA_RULE_INDEX, 0)
            .putExtra(RouteSettingsActivity.EXTRA_RULE_HASH, RoutingProfiles.storedRules(provider.id)[1].hashCode())
        try {
            ActivityScenario.launch<RouteSettingsActivity>(intent).use {
                editorLoaded()
                // Its text can be read and selected, not changed.
                field(R.string.route_editor_sites).assert(hasText(rule.domains)).assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, false))
                // A choice does nothing.
                compose.onNode(hasText(context.getString(R.string.route_proxy)) and hasAnyAncestor(hasTestTag(EDITOR_FORM))).performScrollTo().performClick()
                settle()
                assertTrue(text(EDITOR_SENTENCE).endsWith(context.getString(R.string.route_block)))
                // Every app by name, as there is no list to open.
                compose.onNodeWithTag(ROUTE_EDITOR_APPS).assert(hasText(label)).assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
                compose.onNodeWithContentDescription(context.getString(R.string.route_editor_save)).assertDoesNotExist()
                compose.onNodeWithTag(ROUTE_EDITOR_TRY).performTextReplacement("www.example.net")
                settle()
                // Try it checks the rule shown: it catches the site for its app only.
                assertEquals(context.getString(R.string.route_editor_try_maybe, label), text(ROUTE_EDITOR_TRY_RESULT))
            }
        } finally {
            RoutingProfiles.list().filter { it.id !in before }.forEach { RoutingProfiles.delete(it.id) }
        }
        assertFalse(ProfileDatabase.rulesDao.allRules().any { it.name == names[5] })
    }

    @Test
    fun aRuleThatUsesAFoldedFieldOpensWithItShown() {
        val rule = ProfileDatabase.rulesDao.allRules().single { it.name == names[4] }
        val intent = Intent(context, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
        ActivityScenario.launch<RouteSettingsActivity>(intent).use {
            editorLoaded()
            field(R.string.route_editor_protocols).assert(hasText("tls"))
        }
    }

    // Leaving with changes asks first; No leaves them unsaved.
    @Test
    fun leavingTheEditorWithChangesAsksFirst() {
        val rule = ProfileDatabase.rulesDao.allRules().single { it.name == names[1] }
        val intent = Intent(context, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
        ActivityScenario.launch<RouteSettingsActivity>(intent).use { scenario ->
            editorLoaded()
            field(R.string.route_editor_ports).performTextReplacement("9443")
            settle()
            field(R.string.route_editor_ports).assert(hasText("9443"))
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            settle()
            scenario.onActivity { assertFalse(it.isFinishing) }
            // Yes, No, Cancel: No leaves without saving.
            clickDialogButton("android:id/button2")
            await("the editor to close") { scenario.state == Lifecycle.State.DESTROYED }
        }
        assertEquals("8443", ProfileDatabase.rulesDao.getById(rule.id)?.port)
    }

    // Routing profiles: a saved one lists its rules, and its menu puts it in use. Rules named like the test's own, there
    // before (one is made when none is), come back from the switch with new ids and outlast the test's cleanup.
    @Test
    fun aRoutingProfileShowsItsRulesAndItsMenuSwitchesToIt() {
        val lookAlikes = listOf("Route test sites", "Route test far 1")
        fun count(name: String) = ProfileDatabase.rulesDao.allRules().count { it.name == name }
        val made = lookAlikes.filter { count(it) == 0 }
        runBlocking { made.forEach { ProfileManager.createRule(RuleEntity(name = it, port = "9", outbound = -1)) } }
        val counts = lookAlikes.associateWith(::count)
        try {
            switchesToAProfile()
            clean()
            for (name in lookAlikes) assertEquals(name, counts.getValue(name), count(name))
        } finally {
            // Only the ones made here: no other rule has their names.
            runBlocking { ProfileDatabase.rulesDao.allRules().filter { it.name in made }.forEach { ProfileManager.deleteRule(it.id) } }
        }
    }

    private fun switchesToAProfile() {
        val before = RoutingProfiles.list().map { it.id }.toSet()
        val active = RoutingProfiles.activeId
        val rules = JSONArray().put(BackupFormatV2.encodeRule(RuleEntity(name = names[5], enabled = true, domains = "domain:example.net", outbound = -2)))
        // A profile of the same name would be replaced: this one's is new.
        val name = "Route test profile $run"
        val profile = runBlocking { RoutingProfiles.store(RoutingProfiles.Profile(0L, name, JSONObject().put("rules", rules), "")) }
        try {
            ActivityScenario.launch(RoutingProfilesActivity::class.java).use {
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(ROUTING_PROFILE)).fetchSemanticsNodes().isNotEmpty() }
                val row = hasTestTag(ROUTING_PROFILE) and hasText(name)
                compose.onNodeWithTag(ROUTING_PROFILES_LIST).performScrollToNode(row)
                // It says what a switch brings: its one rule, and only rules (it saved no settings).
                val summary = context.resources.getQuantityString(R.plurals.routing_profile_rules, 1, 1) + " · " + context.getString(R.string.routing_profile_restores_rules)
                compose.onNode(row).assert(hasText(summary)).performClick()
                compose.onNodeWithText(context.getString(R.string.routing_profile_switch)).performClick()
                settle()
                assertEquals(profile.id, RoutingProfiles.activeId)
                compose.onNode(row).assert(hasText(context.getString(R.string.routing_profile_active, summary)))
            }
        } finally {
            runBlocking {
                if (RoutingProfiles.activeId == profile.id) RoutingProfiles.list().firstOrNull { it.id == active }?.let { RoutingProfiles.switchTo(it.id) } ?: RoutingProfiles.switchToOwn()
                RoutingProfiles.list().filter { it.id !in before }.forEach { RoutingProfiles.delete(it.id) }
            }
        }
    }

    // Rule sets: the two databases the app updates, and another one, which a screen reader removes with Undo first.
    @Test
    fun ruleSetsListTheDatabasesAndAScreenReaderRemovesAnImportedOne() {
        val folder = context.getExternalFilesDir(null) ?: context.filesDir
        // A new file: one already there stays as it is.
        val custom = File.createTempFile("route-test", ".db", folder)
        try {
            ActivityScenario.launch(AssetsActivity::class.java).use {
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(RULE_SET)).fetchSemanticsNodes().size >= 3 }
                for (name in listOf("geoip.db", "geosite.db")) {
                    val row = hasTestTag(RULE_SET) and hasAnyDescendant(hasText(name))
                    compose.onNode(hasText(name) and hasAnyAncestor(row), useUnmergedTree = true).assertExists()
                    compose.onNode(hasText(context.getString(R.string.group_update)) and hasAnyAncestor(row), useUnmergedTree = true).assertExists()
                }
                compose.onNodeWithTag(RULE_SETS_LIST).performScrollToNode(hasText(custom.name))
                val row = compose.onNode(hasAnyDescendant(hasText(custom.name)) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions), useUnmergedTree = true)
                val remove = row.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == context.getString(R.string.delete) }
                compose.runOnUiThread { assertTrue(remove.action()) }
                compose.waitUntil(5_000) { compose.onAllNodes(hasText(custom.name)).fetchSemanticsNodes().isEmpty() }
                // A read of the folder while its Undo waits leaves it out.
                it.onActivity { activity -> activity.reloadAssets() }
                settle()
                assertTrue(compose.onAllNodes(hasText(custom.name)).fetchSemanticsNodes().isEmpty())
                // Kept for Undo until the snackbar goes, then deleted.
                await("the file's removal", 15_000) { !custom.exists() }
            }
        } finally {
            custom.delete()
        }
    }

    private fun routing(block: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        // The screen is built ahead, hidden: it shows once the transaction has run.
        scenario.onActivity {
            it.show(Destination.Routing)
            it.supportFragmentManager.executePendingTransactions()
        }
        // Loaded: the tests' rules are there (Everything else shows before the rules are read).
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(ROUTE_RULE)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        block(scenario)
    }

    private fun editorLoaded() = compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }

    // A text field by its label, editable or shown to read.
    private fun field(label: Int) = compose.onNode(hasText(context.getString(label)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText))

    private fun clickDialogButton(id: String) {
        await("the dialog") { instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId(id)?.isNotEmpty() == true }
        instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId(id).single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun ruleMatcher(name: String) = hasTestTag(ROUTE_RULE) and hasContentDescription(name, substring = true)

    private fun rule(name: String) = compose.onNode(ruleMatcher(name))

    private fun SemanticsNodeInteraction.description() = fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString()

    private fun actions(name: String) = rule(name).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

    private fun act(name: String, label: String) {
        val action = rule(name).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
        compose.runOnUiThread { assertTrue(action.action()) }
        settle()
    }

    private fun tab(name: String) = compose.onNode(hasText(name) and hasAnyAncestor(hasTestTag(ROUTE_TABS)))

    private fun useRules() {
        compose.onNode(hasText(context.getString(R.string.route_rules_use)) and hasClickAction()).performClick()
        settle()
    }

    private fun globalMode() = compose.onNode(hasText(context.getString(R.string.global_mode)) and hasAnyAncestor(hasTestTag(ROUTE_TRAFFIC)))

    // The answer to [text], fresh: the field is cleared first, which takes the old answer away at once.
    private fun ask(text: String) {
        compose.onNodeWithTag(ROUTE_PROBE).performTextReplacement("")
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag(ROUTE_ANSWER)).fetchSemanticsNodes().isEmpty() }
        if (text.isEmpty()) return
        compose.onNodeWithTag(ROUTE_PROBE).performTextReplacement(text)
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(ROUTE_ANSWER)).fetchSemanticsNodes().isNotEmpty() }
        settle()
    }

    // The tag's node and what it holds, read out as text.
    private fun text(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().text()

    private fun textOrNull(tag: String) = runCatching { text(tag) }.getOrNull()

    private fun SemanticsNode.text(): String = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty() + children.joinToString("") { it.text() }

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue("timed out waiting for $what", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(100)
        }
    }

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
        compose.waitForIdle()
        Thread.sleep(800)
        compose.waitForIdle()
    }
}
