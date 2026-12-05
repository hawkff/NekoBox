package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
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
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
import xyz.nekobyte.nekobox.ui.compose.Highlighted

/**
 * The Routing screen says where traffic goes with the core's own matching; Global mode and Split tunneling lead it, a
 * screen reader moves and removes rules through actions, its options are a page of it that the Settings search opens,
 * and the local API opens it, its routing profiles and its rule sets. The editor makes the rule it shows.
 */
@RunWith(AndroidJUnit4::class)
class RouteScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val names = listOf("Route test sites", "Route test port", "Route test made", "Route test off", "Route test protocol", "Route test theirs")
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
        ProfileDatabase.rulesDao.allRules().filter { it.name in names }.forEach { ProfileManager.deleteRule(it.id) }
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
        assertEquals(context.resources.getQuantityString(R.plurals.route_answer_doubts, 2, 2), text(ROUTE_ANSWER_NOTES))

        // An off rule says Off, and is heard as off.
        ask("")
        compose.onNodeWithTag(ROUTE_LIST).performScrollToNode(ruleMatcher(names[3]))
        val off = rule(names[3]).assertIsDisplayed().description()
        assertTrue(off, off.contains(context.getString(R.string.route_rule_off)))

        // Not a site or an address: an app, by the name the launcher shows.
        val label = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        ask(label)
        assertTrue(text(ROUTE_ANSWER_NOTES).startsWith(context.getString(R.string.route_test_app, label)))
        // A package name reads like a site, but an installed app's means the app.
        ask(context.packageName)
        assertTrue(text(ROUTE_ANSWER_NOTES).startsWith(context.getString(R.string.route_test_app, label)))
    }

    @Test
    fun aSubscriptionsRulesHaveATabThatPutsThemInUseAndMyRulesTakesThemBack() {
        val before = RoutingProfiles.list().map { it.id }.toSet()
        val (group, provider) = runBlocking {
            val group = GroupManager.createGroup(ProxyGroup(name = "Route test provider"))
            val rules = JSONArray().put(BackupFormatV2.encodeRule(RuleEntity(name = names[5], enabled = true, domains = "domain:example.net", outbound = -2)))
            group to RoutingProfiles.store(RoutingProfiles.Profile(0L, "Provider", JSONObject().put("rules", rules), RoutingProfiles.subscriptionSource(group.id)))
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

    // RowActions on rules: what a drag or a swipe does, as actions a screen reader offers on each rule it may change.
    @Test
    fun aScreenReaderMovesAndRemovesRulesWithoutDragging() = routing {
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
        // Kept for Undo until the snackbar goes, then removed.
        await("the removal", 15_000) { names[4] !in order() }
    }

    @Test
    fun globalModeAndSplitTunnelingLeadTheScreenAndTheTesterFollowsGlobalMode() {
        DataStore.proxyApps = false
        routing {
            val top = compose.onNodeWithTag(ROUTE_TRAFFIC)
            // The truthful copy: the rules are skipped, the rest still applies.
            compose.onNode(hasText(context.getString(R.string.global_mode_summary)) and hasAnyAncestor(hasTestTag(ROUTE_TRAFFIC)), useUnmergedTree = true).assertExists()
            top.assertIsDisplayed()
            split().assert(hasText(context.getString(R.string.split_tunneling_off)))
            DataStore.bypass = false
            DataStore.individual = "com.example.one\ncom.example.two\ncom.example.three"
            DataStore.proxyApps = true
            compose.waitUntil(5_000) { split().fetchSemanticsNode().text().contains(context.resources.getQuantityString(R.plurals.split_tunneling_only, 3, 3)) }
            DataStore.bypass = true
            compose.waitUntil(5_000) { split().fetchSemanticsNode().text().contains(context.resources.getQuantityString(R.plurals.split_tunneling_skip, 3, 3)) }
            DataStore.proxyApps = false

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

    @Test
    fun routingOptionsAreAPageOfRoutingAndTheSettingsSearchOpensThem() = routing { scenario ->
        val bypassLan = context.getString(R.string.route_opt_bypass_lan)
        compose.onNode(hasContentDescription(context.getString(R.string.more_options)) and (hasAnyAncestor(hasTestTag(APP_BAR)) or hasAnyAncestor(hasTestTag(GLASS_BAR)))).performClick()
        compose.onNodeWithText(context.getString(R.string.routing_options)).performClick()
        settle()
        compose.onNode(hasText(bypassLan) and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).assertIsDisplayed()
        // Split tunneling is on the screen itself, above the rules.
        compose.onNode(hasText(context.getString(R.string.split_tunneling)) and hasAnyAncestor(hasTestTag(SETTINGS_LIST))).assertDoesNotExist()
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        scenario.onActivity { assertTrue(it.currentScreen() is RouteFragment) }

        // Settings no longer lists Routing; its search finds the options and opens them here.
        assertFalse(SettingsPages.hub(context).any { it.key == ROUTING_OPTIONS })
        scenario.onActivity { it.displayFragmentWithId(R.id.nav_settings) }
        settle()
        compose.onNodeWithContentDescription(context.getString(R.string.settings_search_hint)).performClick()
        compose.onNodeWithTag(SETTINGS_SEARCH).performTextInput(bypassLan)
        compose.waitForIdle()
        compose.onAllNodes(hasText(bypassLan) and hasClickAction() and hasAnyAncestor(hasTestTag(SETTINGS_LIST)))[0].performClick()
        val flashing = SemanticsMatcher.expectValue(Highlighted, true)
        compose.waitUntil(5_000) { compose.onAllNodes(flashing).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(flashing).assert(hasText(bypassLan)).assertIsDisplayed()
        scenario.onActivity { assertTrue(it.currentScreen() is RouteFragment) }
    }

    @Test
    fun theLocalApiOpensRoutingItsProfilesAndItsRuleSets() = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        settle()
        runBlocking { ApiUi.navigate("routes") }
        settle()
        scenario.onActivity { assertTrue(it.currentScreen() is RouteFragment) }
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        assertEquals(RoutingProfilesActivity::class.java.name, started { runBlocking { ApiUi.navigate("routing") } }?.component?.className)
        assertEquals(AssetsActivity::class.java.name, started { runBlocking { ApiUi.navigate("assets") } }?.component?.className)
    }

    @Test
    fun theEditorMakesTheRuleItDescribes() {
        val intent = Intent(context, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_DOMAIN, "example.net")
        ActivityScenario.launch<RouteSettingsActivity>(intent).use { scenario ->
            settle()
            lateinit var root: View
            scenario.onActivity { root = it.window.decorView }
            // A rule without detected protocols, sources, rule DNS or custom JSON keeps them folded.
            instrumentation.runOnMainSync {
                assertEquals(View.GONE, root.findViewById<View>(R.id.more).visibility)
                root.findViewById<View>(R.id.more_toggle).performClick()
            }
            settle()
            instrumentation.runOnMainSync {
                assertEquals(View.VISIBLE, root.findViewById<View>(R.id.more).visibility)
                root.findViewById<EditText>(R.id.name).setText(names[2])
                root.findViewById<View>(R.id.to_block).performClick()
                root.findViewById<EditText>(R.id.try_probe).setText("www.example.net")
            }
            settle()
            assertEquals(context.getString(R.string.route_editor_sentence, "example.net", context.getString(R.string.route_block)), editorText(root, R.id.sentence))
            assertEquals(context.getString(R.string.route_editor_try_catches), editorText(root, R.id.try_result))
            instrumentation.runOnMainSync { root.findViewById<View>(R.id.action_apply).performClick() }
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
        val rules = JSONArray().put(BackupFormatV2.encodeRule(RuleEntity(name = "first", domains = "first.example"))).put(BackupFormatV2.encodeRule(rule))
        val provider = runBlocking { RoutingProfiles.store(RoutingProfiles.Profile(0L, "Provider", JSONObject().put("rules", rules), RoutingProfiles.subscriptionSource(Long.MAX_VALUE))) }
        // A set not in use gives the rule by its place in the set and its hash; a stale place still finds it.
        val intent = Intent(context, RouteSettingsActivity::class.java).putExtra(RouteSettingsActivity.EXTRA_READ_ONLY, true)
            .putExtra(RouteSettingsActivity.EXTRA_RULE_SET, provider.id).putExtra(RouteSettingsActivity.EXTRA_RULE_INDEX, 0)
            .putExtra(RouteSettingsActivity.EXTRA_RULE_HASH, RoutingProfiles.storedRules(provider.id)[1].hashCode())
        try {
            ActivityScenario.launch<RouteSettingsActivity>(intent).use { scenario ->
                settle()
                lateinit var root: View
                scenario.onActivity { root = it.window.decorView }
                instrumentation.runOnMainSync {
                    val sites = root.findViewById<EditText>(R.id.sites)
                    assertEquals(rule.domains, sites.text.toString())
                    assertFalse(sites.onCheckIsTextEditor())
                    assertTrue(sites.isTextSelectable)
                    assertFalse(sites.isSaveEnabled)
                    assertFalse(root.findViewById<View>(R.id.to_proxy).isClickable)
                    assertFalse(root.findViewById<View>(R.id.apps).isClickable)
                    // Every app by name, as there is no list to open.
                    assertEquals(label, root.findViewById<TextView>(R.id.apps_summary).text.toString())
                    assertEquals(null, root.findViewById<View>(R.id.action_apply))
                    root.findViewById<EditText>(R.id.try_probe).setText("www.example.net")
                }
                settle()
                // Try it checks the rule shown: it catches the site for its app only.
                assertEquals(context.getString(R.string.route_editor_try_maybe, label), editorText(root, R.id.try_result))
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
        ActivityScenario.launch<RouteSettingsActivity>(intent).use { scenario ->
            settle()
            scenario.onActivity {
                assertEquals(View.VISIBLE, it.findViewById<View>(R.id.more).visibility)
                assertEquals("tls", it.findViewById<EditText>(R.id.protocols).text.toString())
            }
        }
    }

    private fun routing(block: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        // The screen is built ahead, hidden: it shows once the transaction has run.
        scenario.onActivity {
            it.displayFragmentWithId(R.id.nav_route)
            it.supportFragmentManager.executePendingTransactions()
        }
        // Loaded: rules or, with none, what everything else does.
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(ROUTE_RULE) or hasTestTag(ROUTE_FALLBACK)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(ROUTE_TRAFFIC).assertIsDisplayed()
        block(scenario)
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

    private fun split() = compose.onNode(hasText(context.getString(R.string.split_tunneling)) and hasClickAction() and hasAnyAncestor(hasTestTag(ROUTE_TRAFFIC)))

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

    private fun editorText(root: View, id: Int): String {
        var text = ""
        instrumentation.runOnMainSync { text = root.findViewById<TextView>(id).text.toString() }
        return text
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        compose.waitForIdle()
        Thread.sleep(800)
        compose.waitForIdle()
    }
}
