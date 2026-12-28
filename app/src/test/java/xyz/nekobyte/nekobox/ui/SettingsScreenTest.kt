package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.fragment.app.FragmentActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DEFAULT_HTTP_PROXY_BYPASS
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsPresetGroup
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.dnsPresets
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.widget.glass.Glass

/** The Settings screen's rows act as their settings say: what a tap opens, what a switch saves, when a row is on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var controller: ActivityController<FragmentActivity>

    // Every activity gets the app's theme, the recreated one too; Robolectric draws no glass.
    private val themed = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
            Theme.apply(activity)
            Glass.enabled = false
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    @Before
    fun setUp() {
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DataStore.serviceState = BaseService.State.Stopped
        app.registerActivityLifecycleCallbacks(themed)
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
        app.unregisterActivityLifecycleCallbacks(themed)
    }

    private val activity get() = controller.get()

    private fun show(screen: ComposeToolbarFragment) {
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        activity.supportFragmentManager.beginTransaction().add(android.R.id.content, screen).commitNow()
        compose.waitForIdle()
    }

    /** Settings on show, at the page of the hub row [page] when given. */
    private fun settings(page: Int? = null) {
        show(SettingsFragment())
        if (page != null) inView(hasText(app.getString(page))).performClick()
        compose.waitForIdle()
    }

    /** Routing on show; with [options], at its options page. */
    private fun routing(options: Boolean = false) {
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val screen = RouteFragment()
        activity.supportFragmentManager.beginTransaction().add(android.R.id.content, screen).commitNow()
        screen.showPage(options, setting = null)
        compose.waitForIdle()
    }

    // Lists compose only the rows in view.
    private fun inView(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.onNode(hasTestTag(SETTINGS_LIST)).performScrollToNode(matcher)
        return compose.onNode(matcher)
    }

    private fun row(title: Int) = compose.onNode(hasText(app.getString(title)) and hasClickAction())

    private fun switch(title: Int) = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch) and (hasText(app.getString(title)) or hasContentDescription(app.getString(title))))

    // Split tunneling's row body, not its switch.
    private fun splitBody() = compose.onNode(hasText(app.getString(R.string.split_tunneling)) and hasClickAction() and SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))

    private fun startedAppList() = shadowOf(activity).nextStartedActivity?.component?.className == SplitTunnelingActivity::class.java.name

    /** Each page opens from its hub row and shows every row its file has, but those that follow another setting. */
    @Test
    fun everyPageShowsItsRows() {
        settings()
        val followers = setOf(Key.RULES_GEOSITE_URL, Key.RULES_GEOIP_URL, Key.CHECK_UPDATES, Key.GPS_SPOOFING_REMOVE)
        for (page in SettingsPages.hub(app)) {
            inView(hasText(page.title) and hasClickAction()).performClick()
            compose.waitForIdle()
            val rows = readSettingsSchema(app, SettingsPages.byKey.getValue(page.key!!)).filter { it.key !in followers && it.key !in SettingsPages.unavailableKeys() }
            for (row in rows) inView(hasText(row.title)).assertExists()
            compose.onNodeWithContentDescription(app.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).performClick()
            compose.waitForIdle()
        }
    }

    /** Routing options show every routing setting but Split tunneling, which is a row of its own on the Settings hub. */
    @Test
    fun routingOptionsShowTheirRowsButSplitTunneling() {
        routing(options = true)
        val followers = setOf(Key.RULES_GEOSITE_URL, Key.RULES_GEOIP_URL)
        val rows = readSettingsSchema(app, R.xml.settings_route).filter { it.key !in followers && it.key != Key.PROXY_APPS }
        for (row in rows) inView(hasText(row.title)).assertExists()
        compose.onNode(hasText(app.getString(R.string.split_tunneling))).assertDoesNotExist()
    }

    /** The Routing screen keeps Global mode and leaves Split tunneling to Settings. */
    @Test
    fun routingShowsGlobalModeButNotSplitTunneling() {
        routing()
        compose.onNode(hasTestTag(ROUTE_TRAFFIC)).assertExists()
        compose.onNode(hasText(app.getString(R.string.global_mode))).assertExists()
        compose.onNode(hasText(app.getString(R.string.split_tunneling))).assertDoesNotExist()
    }

    @Test
    fun lanSummariesFollowServiceModeAndGlobalModeWithoutChangingEitherBypass() {
        DataStore.serviceMode = Key.MODE_VPN
        DataStore.globalMode = false
        DataStore.bypassLan = false
        DataStore.bypassLanInCore = true
        routing(options = true)
        inView(hasText(app.getString(R.string.bypass_lan_summary))).assertExists()
        DataStore.serviceMode = Key.MODE_PROXY
        inView(hasText(app.getString(R.string.lan_proxy_only))).assertExists()
        DataStore.globalMode = true
        inView(hasText(app.getString(R.string.lan_proxy_global))).assertExists()
        inView(hasText(app.getString(R.string.lan_fallback_global))).assertExists()
        DataStore.globalMode = false
        inView(hasText(app.getString(R.string.bypass_lan_in_core_summary))).assertExists()
        assertFalse(DataStore.bypassLan)
        assertTrue(DataStore.bypassLanInCore)
    }

    @Test
    fun remoteListIntervalShowsTheEffectiveDuration() {
        DataStore.rulesUpdateInterval = "0"
        routing(options = true)
        inView(hasText(app.getString(R.string.ruleset_update_daily))).assertExists()
        DataStore.rulesUpdateInterval = "8"
        inView(hasText("8h")).assertExists()
        DataStore.rulesUpdateInterval = "30m"
        inView(hasText("30m")).assertExists()
    }

    /** On the Settings hub: the row asks its question and says Off or the mode and count. */
    @Test
    fun splitTunnelingsHubRowSaysWhichAppsUseTheVpn() {
        DataStore.proxyApps = false
        DataStore.bypass = false
        DataStore.individual = "com.example.browser\ncom.example.mail"
        settings()
        val summary = app.getString(R.string.split_tunneling_summary)
        splitBody().assert(hasText(summary + "\n" + app.getString(R.string.split_tunneling_off)))
        DataStore.proxyApps = true
        compose.waitForIdle()
        splitBody().assert(hasText(summary + "\n" + app.resources.getQuantityString(R.plurals.split_tunneling_only, 2, 2)))
        DataStore.bypass = true
        compose.waitForIdle()
        splitBody().assert(hasText(summary + "\n" + app.resources.getQuantityString(R.plurals.split_tunneling_skip, 2, 2)))
    }

    @Test
    fun splitTunnelingsBodyOpensTheAppListAndItsSwitchOnlyToggles() {
        DataStore.proxyApps = false
        DataStore.individual = ""
        settings()
        // The body opens the list and leaves the setting alone.
        splitBody().performClick()
        assertTrue(startedAppList())
        assertFalse(DataStore.proxyApps)
        // On with no app chosen opens the list to pick some; off opens nothing.
        switch(R.string.split_tunneling).performClick()
        assertTrue(DataStore.proxyApps)
        assertTrue(startedAppList())
        switch(R.string.split_tunneling).performClick()
        compose.waitForIdle()
        assertFalse(DataStore.proxyApps)
        switch(R.string.split_tunneling).assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        assertNull(shadowOf(activity).nextStartedActivity)
        DataStore.individual = "com.example.browser"
        switch(R.string.split_tunneling).performClick()
        assertTrue(DataStore.proxyApps)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun trafficStatisticsStayEditableWhateverTheNotificationSpeeds() {
        settings(R.string.settings_notification)
        for (interval in listOf(1000, 0)) {
            DataStore.speedInterval = interval
            compose.waitForIdle()
            val before = DataStore.profileTrafficStatistics
            inView(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch) and hasText(app.getString(R.string.profile_traffic_statistics))).assertIsEnabled().performClick()
            assertEquals(!before, DataStore.profileTrafficStatistics)
        }
    }

    /**
     * Under Dynamic, Material You shows no switch and is not saved. Then Nord, as the theme picker does it: saved, the
     * screen recreated on the same page. The switch comes back off, and the setting stays off.
     */
    @Test
    fun leavingDynamicKeepsMaterialYouOff() {
        DataStore.materialYou = false
        DataStore.appTheme = Theme.DYNAMIC
        settings(R.string.settings_appearance)
        compose.onNodeWithText(app.getString(R.string.material_you)).assertIsNotEnabled()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState))
            .assertHasNoClickAction()

        DataStore.appTheme = Theme.NORD
        controller.recreate()
        compose.waitForIdle()
        switch(R.string.material_you).assertIsEnabled().assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        assertFalse(DataStore.materialYou)
        assertFalse(Theme.materialYou(Theme.NORD))
    }

    @Test
    fun aGlassPickerShowsTheDefaultForAStoredValueItDoesNotOfferAndSavesItOnlyWhenPicked() {
        DataStore.glassOpacity = "025"
        DataStore.glassBlur = "+0"
        try {
            settings(R.string.settings_appearance)
            // The pickers follow the Liquid glass switch.
            DataStore.liquidGlass = true
            compose.waitForIdle()
            val standard = app.getString(R.string.glass_opacity_standard)
            compose.onNode(hasText(app.getString(R.string.glass_opacity)) and hasText(standard) and hasClickAction()).assertIsEnabled()
            inView(hasText(app.getString(R.string.glass_blur)) and hasText(app.getString(R.string.glass_blur_standard))).assertExists()
            // Opening the page writes nothing.
            assertEquals("025", DataStore.glassOpacity)
            assertEquals("+0", DataStore.glassBlur)
            // Picking the row shown, Standard, saves it over the stored value; the blur, not picked, stays.
            inView(hasText(app.getString(R.string.glass_opacity)) and hasClickAction()).performClick()
            compose.onNode(hasText(standard) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
            assertEquals("50", DataStore.glassOpacity)
            assertEquals("+0", DataStore.glassBlur)
        } finally {
            DataStore.liquidGlass = false
            DataStore.glassOpacity = "${Glass.DEFAULT_OPACITY}"
            DataStore.glassBlur = "${Glass.DEFAULT_BLUR_DP}"
        }
    }

    @Test
    fun proxyEngineDefaultsToSingBoxAndOffersApplyWhenChanged() {
        DataStore.serviceState = BaseService.State.Connected
        ServiceReload.reset()
        try {
            settings(R.string.settings_connection)
            assertEquals(Key.ENGINE_SING_BOX, DataStore.proxyEngine)
            val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
            val labels = app.resources.getStringArray(R.array.proxy_engines)
            val values = listOf(Key.ENGINE_SING_BOX, Key.ENGINE_AUTO, Key.ENGINE_XRAY, Key.ENGINE_XRAY_ONLY)
            assertEquals(values.size, labels.size)
            inView(hasText(app.getString(R.string.proxy_engine)) and hasText("sing-box")).performClick()
            compose.onNode(hasText("sing-box") and radio).assertIsSelected()
            for (index in listOf(1, 2, 3, 0)) {
                compose.onNode(hasText(labels[index]) and radio).performClick()
                compose.waitForIdle()
                assertEquals(values[index], DataStore.proxyEngine)
                assertTrue(ServiceReload.pending.value)
                val entry = row(R.string.proxy_engine).assert(hasText(labels[index]))
                if (index != 0) entry.performClick()
            }
            DataStore.configurationStore.putString(Key.PROXY_ENGINE, "unknown")
            compose.waitForIdle()
            row(R.string.proxy_engine).assert(hasText("sing-box"))
        } finally {
            DataStore.serviceState = BaseService.State.Stopped
            ServiceReload.reset()
        }
    }

    /** With no service mode stored, the checked VPN row is what is in effect: picking it saves nothing and stops nothing. */
    @Test
    fun pickingTheChoiceInEffectChangesNothing() {
        DataStore.configurationStore.remove(Key.SERVICE_MODE)
        DataStore.serviceState = BaseService.State.Connected
        try {
            settings(R.string.settings_connection)
            inView(hasText(app.getString(R.string.service_mode)) and hasClickAction()).performClick()
            val vpn = app.resources.getStringArray(R.array.service_modes)[app.resources.getStringArray(R.array.service_mode_values).indexOf(Key.MODE_VPN)]
            compose.onNode(hasText(vpn) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).assertIsSelected().performClick()
            compose.waitForIdle()
            assertNull(DataStore.configurationStore.getString(Key.SERVICE_MODE))
            assertEquals(BaseService.State.Connected, DataStore.serviceState)
        } finally {
            DataStore.serviceState = BaseService.State.Stopped
        }
    }

    @Test
    fun firewallOpensAppRulesAndReturnsToUniversalControls() {
        val screen = FirewallFragment()
        show(screen)
        compose.onNodeWithText(app.getString(R.string.firewall_apps)).performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.runOnIdle { assertTrue(screen.onBackPressed()) }
        compose.onNodeWithText(app.getString(R.string.firewall_new)).assertIsDisplayed()
        compose.runOnIdle { assertFalse(screen.onBackPressed()) }
    }

    /** Remote DNS is a list, one server a line, as the core reads it: two servers are saved and come back in the editor. */
    @Test
    fun remoteDnsTakesOneServerALine() {
        val servers = "https://dns.example/dns-query\ntls://1.1.1.1"
        show(DnsFragment())
        val row = hasText(app.getString(R.string.remote_dns)) and hasClickAction()
        inView(row).performClick()
        compose.onNode(hasTestTag("dns_resolver_custom")).performClick()
        // A box of several lines, not a single-line field (56 dp).
        val height = compose.onNode(hasSetTextAction()).fetchSemanticsNode().size.height / app.resources.displayMetrics.density
        assertTrue("the editor is $height dp tall", height > 100)
        compose.onNode(hasSetTextAction()).performTextReplacement("https://dns.example/dns-query\ntls://bad host")
        compose.onNode(hasText(app.getString(android.R.string.ok)) and hasClickAction()).assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement(servers)
        compose.onNode(hasText(app.getString(android.R.string.ok)) and hasClickAction()).performClick()
        compose.waitForIdle()
        assertEquals(servers, DataStore.remoteDns)
        inView(row).performClick()
        compose.onNode(hasTestTag("dns_resolver_custom")).performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(servers)))
    }

    @Test
    fun aHostedResolverRequiresConfirmationAndOnlyChangesTheChosenRole() {
        val old = "# direct\nhttps://direct.example/dns-query\n\ntls://1.1.1.1"
        DataStore.directDns = old
        val remote = DataStore.remoteDns
        val mode = DnsSettings.mode
        val choice = dnsPresets(app).first { it.group == DnsPresetGroup.COMMUNITY }
        show(DnsFragment())
        inView(hasTestTag("dns_resolver_${Key.DIRECT_DNS}")).performClick()
        compose.onNode(hasTestTag("dns_resolver_search")).performTextReplacement(choice.endpoint.url)
        val radio = hasText(choice.name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        fun pick() {
            compose.onNode(hasTestTag("dns_resolver_choices")).performScrollToNode(radio)
            compose.onNode(radio).performClick()
        }
        pick()
        compose.onNode(hasText(app.getString(android.R.string.cancel)) and hasClickAction()).performClick()
        assertEquals(old, DataStore.directDns)
        pick()
        compose.onNode(hasText(app.getString(R.string.dns_screen_use)) and hasClickAction()).performClick()
        assertEquals("# direct\n${choice.endpoint.url}\n\ntls://1.1.1.1", DataStore.directDns)
        assertEquals(remote, DataStore.remoteDns)
        assertNull(DnsSettings.endpoint)
        assertEquals(mode, DnsSettings.mode)
    }

    @Test
    fun standaloneSetupRequiresAnEncryptedAddressAndALiteralIpAndDoesNotSwitchModes() {
        val mode = DnsSettings.mode
        val remote = DataStore.remoteDns
        val direct = DataStore.directDns
        val endpoint = dnsPresets(app).first().endpoint
        show(DnsFragment())
        inView(hasTestTag("dns_resolver_${DnsSettings.ENDPOINT}")).performClick()
        compose.onNode(hasTestTag("dns_resolver_custom")).performClick()
        val ok = hasText(app.getString(android.R.string.ok)) and hasClickAction()
        val address = hasTestTag("dns_resolver_address")
        val bootstrap = hasTestTag("dns_resolver_bootstrap")
        compose.onNode(address).performTextReplacement("udp://1.1.1.1")
        compose.onNode(bootstrap).performTextReplacement(endpoint.bootstrap)
        compose.onNode(ok).assertIsNotEnabled()
        compose.onNode(address).performTextReplacement(endpoint.url)
        compose.onNode(bootstrap).performTextReplacement("bootstrap.example")
        compose.onNode(ok).assertIsNotEnabled()
        compose.onNode(bootstrap).performTextReplacement(endpoint.bootstrap)
        compose.onNode(ok).assertIsEnabled().performClick()
        assertEquals(endpoint, DnsSettings.endpoint)
        assertEquals(mode, DnsSettings.mode)
        assertEquals(remote, DataStore.remoteDns)
        assertEquals(direct, DataStore.directDns)
    }

    /** A recreation, as a theme or night-mode change makes, brings back the open editor with what was typed in it. */
    @Test
    fun anOpenEditorAndItsDraftSurviveARecreation() {
        val draft = "192.0.2.1 a.example"
        show(DnsFragment())
        inView(hasText(app.getString(R.string.dns_hosts)) and hasClickAction()).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement(draft)
        controller.recreate()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(draft)))
        assertEquals("", DataStore.dnsHosts)
        compose.onNode(hasText(app.getString(android.R.string.ok)) and hasClickAction()).performClick()
        assertEquals(draft, DataStore.dnsHosts)
    }

    /**
     * The local API switches the theme to Dynamic and pauses automation while the pages show: Material You turns
     * inert at once, without a recreation, and the automation row says it is paused.
     */
    @Test
    fun rowsFollowTheSettingsTheyDependOnWhenAnotherWriterChangesThem() {
        DataStore.appTheme = Theme.NORD
        DataStore.materialYou = false
        settings(R.string.settings_appearance)
        switch(R.string.material_you).assertIsEnabled()
        DataStore.appTheme = Theme.DYNAMIC
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.material_you)).assertIsNotEnabled()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState))
            .assert(hasText(app.getString(R.string.material_you_dynamic)))
        compose.onNodeWithContentDescription(app.getString(androidx.appcompat.R.string.abc_action_bar_up_description)).performClick()
        compose.waitForIdle()
        DataStore.networkAutomation = true
        inView(hasText(app.getString(R.string.settings_connection)) and hasClickAction()).performClick()
        compose.waitForIdle()
        inView(hasText(app.getString(R.string.network_automation)) and hasText(app.getString(R.string.network_automation_summary))).assertExists()
        DataStore.automationPaused = true
        compose.waitForIdle()
        inView(hasText(app.getString(R.string.network_automation)) and hasText(app.getString(R.string.network_automation_paused))).assertExists()
    }

    /** The connection test's form scrolls, so its last field stays in reach above the keyboard (SettingsDialogsDeviceTest). */
    @Test
    fun theConnectionTestsFormScrollsToItsTimeout() {
        settings(R.string.settings_advanced)
        inView(hasText(app.getString(R.string.connection_test_url)) and hasClickAction()).performClick()
        val timeout = hasText(app.getString(R.string.connection_test_timeout)) and hasSetTextAction()
        compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(timeout)
        compose.onNode(timeout).assertIsDisplayed().performTextReplacement("5000")
        compose.onNode(hasText(app.getString(android.R.string.ok)) and hasClickAction()).performClick()
        assertEquals(5000, DataStore.connectionTestTimeout)
    }

    /** A dialog that followed the first one, the MTU's Custom number, comes back too, with what was typed. */
    @Test
    fun aFollowingDialogAndItsDraftSurviveARecreation() {
        DataStore.mtu = 1500
        settings(R.string.settings_connection)
        inView(hasText(app.getString(R.string.mtu)) and hasClickAction()).performClick()
        compose.onNode(hasText(app.getString(R.string.mtu_custom)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("1420")
        controller.recreate()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("1420")))
        compose.onNode(hasText(app.getString(android.R.string.ok)) and hasClickAction()).performClick()
        assertEquals(1420, DataStore.mtu)
    }

    /** OK on the HTTP proxy bypass list, shown in full while unset, saves that list, so a settings backup holds it. */
    @Test
    fun confirmingTheShownDefaultTextSavesIt() {
        DataStore.configurationStore.remove(Key.HTTP_PROXY_BYPASS)
        settings(R.string.inbound_settings)
        inView(hasText(app.getString(R.string.http_proxy_bypass)) and hasClickAction()).performClick()
        compose.onNode(hasText(app.getString(android.R.string.ok)) and hasClickAction()).performClick()
        compose.waitForIdle()
        assertEquals(DEFAULT_HTTP_PROXY_BYPASS, DataStore.configurationStore.getString(Key.HTTP_PROXY_BYPASS))
    }

    /**
     * Night mode's picker, open when the local API makes the theme dark-only, neither saves a pick nor reopens after a
     * recreation: the night setting and the one remembered from before the dark-only theme stay.
     */
    @Test
    fun aPickerWhoseRowTurnedOffSavesNothingAndDoesNotReopen() {
        DataStore.appTheme = Theme.DYNAMIC
        DataStore.nightTheme = 2
        DataStore.nightThemeBeforeDracula = -1
        val follow = app.getString(R.string.follow_system)
        val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        settings(R.string.settings_appearance)
        val row = hasText(app.getString(R.string.night_mode)) and hasClickAction()
        fun darkOnly() {
            // What the theme picker writes when it enters a dark-only theme.
            DataStore.nightThemeBeforeDracula = 2
            DataStore.nightTheme = 1
            DataStore.appTheme = Theme.DARK_HIGH_CONTRAST
            compose.waitForIdle()
        }
        inView(row).performClick()
        darkOnly()
        compose.onNode(hasText(follow) and radio).performClick()
        compose.waitForIdle()
        assertEquals(1, DataStore.nightTheme)
        assertEquals(2, DataStore.nightThemeBeforeDracula)

        DataStore.appTheme = Theme.DYNAMIC
        DataStore.nightTheme = 2
        DataStore.nightThemeBeforeDracula = -1
        compose.waitForIdle()
        inView(row).performClick()
        compose.onNode(hasText(follow) and radio).assertExists()
        darkOnly()
        controller.recreate()
        compose.waitForIdle()
        compose.onNode(hasText(follow) and radio).assertDoesNotExist()
        assertEquals(1, DataStore.nightTheme)
        assertEquals(2, DataStore.nightThemeBeforeDracula)
    }

    @Test
    fun mtusCustomRowTakesAnyNumberInItsRange() {
        DataStore.mtu = 1500
        settings(R.string.settings_connection)
        inView(hasText(app.getString(R.string.mtu)) and hasClickAction()).performClick()
        compose.onNode(hasText(app.getString(R.string.mtu_custom)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
        val ok = hasText(app.getString(android.R.string.ok)) and hasClickAction()
        compose.onNode(hasSetTextAction()).performTextReplacement("999")
        compose.onNode(ok).assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("1400")
        compose.onNode(ok).assertIsEnabled().performClick()
        assertEquals(1400, DataStore.mtu)
        // Typed in, it shows as Custom.
        inView(hasText(app.getString(R.string.mtu)) and hasText("1400")).performClick()
        compose.onNode(hasText(app.getString(R.string.mtu_custom)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).assertIsSelected()
    }

    @Test
    fun theThemePickerSavesANamedTheme() {
        DataStore.appTheme = Theme.DARK_HIGH_CONTRAST
        settings(R.string.settings_appearance)
        inView(hasText(app.getString(R.string.theme)) and hasClickAction()).performClick()
        compose.onNode(hasText(app.getString(R.string.theme_nord)) and hasClickAction()).performClick()
        compose.waitForIdle()
        assertEquals(Theme.NORD, DataStore.appTheme)
        inView(hasText(app.getString(R.string.theme)) and hasClickAction()).performClick()
        // The last row.
        val dynamic = hasText(app.getString(R.string.theme_dynamic)) and hasClickAction()
        compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(dynamic)
        compose.onNode(dynamic).performClick()
        compose.waitForIdle()
        assertEquals(Theme.DYNAMIC, DataStore.appTheme)
    }

    @Test
    fun aHiddenRowShowsWhenTheSettingItFollowsAllowsIt() {
        DataStore.rulesProvider = 0
        routing(options = true)
        inView(hasText(app.getString(R.string.route_rules_provider)))
        compose.onNode(hasText(app.getString(R.string.rules_geosite_url))).assertDoesNotExist()
        DataStore.rulesProvider = 4
        compose.waitForIdle()
        inView(hasText(app.getString(R.string.rules_geosite_url))).assertExists()
    }
}
