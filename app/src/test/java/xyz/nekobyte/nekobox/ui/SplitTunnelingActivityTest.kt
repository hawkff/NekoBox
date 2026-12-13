package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.view.KeyEvent
import android.widget.TextView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.compose.APP_ROW

/**
 * Split tunneling's screen keeps the stored values as they were: proxyApps from the switch, bypass from the mode,
 * individual as package names one a line; the copied list is the mode line and the names. While the VPN runs, a change
 * offers Apply.
 */
// A phone's height: the mode's two rows and the search come before the apps, which a list composes only in view.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
class SplitTunnelingActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = RuntimeEnvironment.getApplication()
    private lateinit var controller: ActivityController<SplitTunnelingActivity>

    @Before
    fun setUp() {
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        DataStore.liquidGlass = false
        running(false)
        ServiceReload.reset()
        // The app's main process watches the store from its start; this test's application does not.
        ServiceReload.watch()
        install("com.example.browser", 10100)
        install("com.example.mail", 10101)
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized && !controller.get().isDestroyed) controller.pause().stop().destroy()
        running(false)
        ServiceReload.reset()
        DataStore.configurationStore.unregisterChangeListener(ServiceReload)
    }

    // The VPN's state as a connection to the service hears it.
    private fun running(on: Boolean) {
        DataStore.serviceState = if (on) BaseService.State.Connected else BaseService.State.Stopped
    }

    private fun install(packageName: String, uid: Int, system: Boolean = false) = shadowOf(app.packageManager).installPackage(
        PackageInfo().apply {
            this.packageName = packageName
            requestedPermissions = arrayOf(Manifest.permission.INTERNET)
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                this.uid = uid
                if (system) flags = flags or ApplicationInfo.FLAG_SYSTEM
            }
        },
    )

    private fun open() {
        controller = Robolectric.buildActivity(SplitTunnelingActivity::class.java).setup()
        compose.waitUntil(10_000) { compose.onAllNodes(rows).fetchSemanticsNodes().isNotEmpty() }
    }

    private val rows = hasTestTag(APP_ROW)

    private fun row(packageName: String, uid: Int) = compose.onNode(hasText("$packageName ($uid)") and rows)

    private fun menu(item: Int) {
        compose.onNodeWithContentDescription(app.getString(R.string.more_options)).performClick()
        compose.onNodeWithText(app.getString(item)).performClick()
        compose.waitForIdle()
    }

    private fun snackbarText() = controller.get().findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString()

    @Test
    fun theStoredValuesKeepTheirFormat() {
        DataStore.proxyApps = false
        DataStore.bypass = true
        DataStore.individual = "com.example.absent"
        open()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_disabled)).assertExists()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_selected, 1)).assertExists()
        // Opening the screen changes nothing.
        assertFalse(DataStore.proxyApps)
        assertTrue(DataStore.bypass)
        assertEquals("com.example.absent", DataStore.individual)

        row("com.example.browser", 10100).performClick()
        row("com.example.mail", 10101).performClick()
        assertEquals("com.example.absent\ncom.example.browser\ncom.example.mail", DataStore.individual)
        compose.onNode(hasContentDescription(app.getString(R.string.split_tunneling)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).performClick()
        assertTrue(DataStore.proxyApps)
        compose.onNodeWithText(app.getString(R.string.split_tunneling_only_chosen)).performClick()
        assertFalse(DataStore.bypass)
        compose.onNodeWithText(app.getString(R.string.split_tunneling_skip_chosen)).performClick()
        assertTrue(DataStore.bypass)

        menu(R.string.action_export_clipboard)
        assertEquals("true\ncom.example.absent\ncom.example.browser\ncom.example.mail", NekoBox.getClipboardText())
        NekoBox.trySetPrimaryClip("false\ncom.example.mail")
        menu(R.string.action_import)
        assertFalse(DataStore.bypass)
        assertEquals("com.example.mail", DataStore.individual)
        // The VPN is off: nothing to apply.
        assertFalse(ServiceReload.pending.value)
    }

    // Each mode says what it does with the other apps; the chosen one with no app selected says what that means instead.
    @Test
    fun eachModeSaysWhatItMeansAndWhatNoSelectionMeans() {
        DataStore.proxyApps = true
        DataStore.bypass = false
        DataStore.individual = ""
        open()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_only_none)).assertExists()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_skip_chosen_summary)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_skip_chosen)).performClick()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_only_chosen_summary)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_skip_none)).assertExists()
        DataStore.individual = "com.example.browser"
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_skip_chosen_summary)).assertExists()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_skip_none)).assertDoesNotExist()
    }

    @Test
    fun aHiddenSystemAppSharingASelectedUidCountsEvenAfterImport() {
        install("com.example.system", 10100, system = true)
        DataStore.individual = "com.example.browser"
        open()
        compose.onNodeWithText(app.getString(R.string.split_tunneling_selected, 2)).assertExists()
        compose.onNodeWithText(app.getString(R.string.system_apps_hidden_selected, 1)).assertExists()
        row("com.example.system", 10100).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.show_system_apps)).performClick()
        row("com.example.system", 10100).assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
        assertEquals("com.example.browser", DataStore.individual)
    }

    // The local API changes the list and the mode while the screen shows: the screen shows them, Copy copies them, and a
    // tap keeps them.
    @Test
    fun aChangeMadeElsewhereShowsAndIsNotWrittenBackStale() {
        DataStore.bypass = true
        DataStore.individual = "com.example.browser"
        open()
        DataStore.individual = "com.example.mail"
        DataStore.bypass = false
        compose.waitForIdle()
        row("com.example.mail", 10101).assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
        row("com.example.browser", 10100).assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        compose.onNodeWithText(app.getString(R.string.split_tunneling_only_chosen)).assertIsSelected()
        menu(R.string.action_export_clipboard)
        assertEquals("false\ncom.example.mail", NekoBox.getClipboardText())
        row("com.example.browser", 10100).performClick()
        assertEquals("com.example.mail\ncom.example.browser", DataStore.individual)
        assertFalse(DataStore.bypass)
    }

    // The hardware Menu key opens the screen's menu.
    @Test
    fun theMenuKeyOpensTheMenu() {
        open()
        controller.get().onKeyUp(KeyEvent.KEYCODE_MENU, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
        compose.onNodeWithText(app.getString(R.string.invert_selections)).assertExists()
    }

    // A UID that holds an app of the bundled list goes with the apps that need the proxy, the other app sharing it too.
    @Test
    fun autoSelectionTakesAUidWhole() {
        install("be.mygod.vpnhotspot", 10300)
        install("com.example.helper", 10300)
        fun autoSelect(bypass: Boolean): Set<String> {
            DataStore.bypass = bypass
            DataStore.individual = ""
            open()
            menu(R.string.auto_select_proxy_apps)
            compose.onNodeWithText(app.getString(R.string.yes)).performClick()
            compose.waitForIdle()
            controller.pause().stop().destroy()
            return DataStore.individual.lines().filter { it.isNotEmpty() }.toSet()
        }
        assertEquals(setOf("be.mygod.vpnhotspot", "com.example.helper"), autoSelect(bypass = false))
        assertEquals(setOf("com.example.browser", "com.example.mail"), autoSelect(bypass = true))
    }

    // A change while the VPN runs is offered for Apply, in view whatever message shows (a paste), and by the screen
    // recreated (rotated) before it is applied; Apply on the screen applies it. An Apply while another write's offer is on
    // its way leaves nothing pending, and nothing offered.
    @Test
    fun aChangeWhileTheVpnRunsOffersApplyUntilApplied() {
        DataStore.individual = ""
        open()
        running(true)
        compose.waitForIdle()
        assertFalse(offered())
        row("com.example.mail", 10101).performClick()
        compose.waitForIdle()
        assertTrue(offered())
        assertTrue(ServiceReload.pending.value)

        NekoBox.trySetPrimaryClip("false\ncom.example.mail\ncom.example.browser")
        menu(R.string.action_import)
        assertEquals(app.getString(R.string.action_import_msg), snackbarText())
        assertTrue(offered())

        controller.recreate()
        compose.waitForIdle()
        assertTrue(offered())

        compose.onNode(apply).performClick()
        compose.waitUntil(10_000) { !ServiceReload.pending.value }
        compose.waitForIdle()
        assertFalse(offered())

        // Another write, its offer not yet drawn: Apply first.
        DataStore.individual = "com.example.browser"
        runBlocking { ServiceReload.apply() }
        compose.waitForIdle()
        assertFalse(ServiceReload.pending.value)
        assertFalse(offered())

        // The reload restarts the service, which any connection hears; a stop after that clears what is pending.
        DataStore.serviceState = BaseService.State.Stopped
        DataStore.serviceState = BaseService.State.Connecting
        DataStore.serviceState = BaseService.State.Connected
        row("com.example.mail", 10101).performClick()
        assertTrue(ServiceReload.pending.value)
        DataStore.serviceState = BaseService.State.Stopped
        compose.waitUntil(5_000) { !ServiceReload.pending.value }
    }

    // Global mode (Routing, Home's menu, the local API) waits for the same Apply while the VPN runs.
    @Test
    fun globalModeWaitsForTheSameApplyWhileTheVpnRuns() {
        DataStore.globalMode = true
        assertFalse(ServiceReload.pending.value)
        running(true)
        DataStore.globalMode = false
        assertTrue(ServiceReload.pending.value)
    }

    private val apply = hasText(app.getString(R.string.apply)) and hasClickAction() and hasAnyAncestor(hasTestTag(APPLY_BAR))

    private fun offered() = compose.onAllNodes(apply).fetchSemanticsNodes().isNotEmpty()
}
