package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.widget.TextView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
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
        DataStore.serviceState = BaseService.State.Stopped
        SplitTunnelingReload.pending = false
        install("com.example.browser", 10100)
        install("com.example.mail", 10101)
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized && !controller.get().isDestroyed) controller.pause().stop().destroy()
        DataStore.serviceState = BaseService.State.Idle
        SplitTunnelingReload.pending = false
    }

    private fun install(packageName: String, uid: Int) = shadowOf(app.packageManager).installPackage(
        PackageInfo().apply {
            this.packageName = packageName
            requestedPermissions = arrayOf(Manifest.permission.INTERNET)
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                this.uid = uid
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
        assertFalse(SplitTunnelingReload.pending)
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

    @Test
    fun aChangeWhileTheVpnRunsOffersApply() {
        DataStore.individual = ""
        open()
        assertNull(snackbarText())
        DataStore.serviceState = BaseService.State.Connected
        row("com.example.mail", 10101).performClick()
        compose.waitForIdle()
        assertEquals(app.getString(R.string.need_reload), snackbarText())
        assertTrue(SplitTunnelingReload.pending)
    }
}
