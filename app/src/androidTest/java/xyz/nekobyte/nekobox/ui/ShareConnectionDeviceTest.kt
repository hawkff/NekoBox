package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.ClipboardManager
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.getSystemService
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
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
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.widget.QRCodeDialog
import com.google.android.material.R as MaterialR

/**
 * Share connection in Compose, opened by the local API as `sharing`: the password shows only on request and is hidden
 * again after a recreation; copies are marked sensitive; a code opens in a secure window that a recreation does not
 * bring back; Regenerate replaces the password. Sharing is not switched on, so the service is not started.
 */
@RunWith(AndroidJUnit4::class)
class ShareConnectionDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var secret: String? = null

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        secret = DataStore.configurationStore.getString(Key.SHARE_SECRET)
    }

    @After
    fun tearDown() {
        DataStore.configurationStore.putString(Key.SHARE_SECRET, secret)
    }

    private fun shows(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    // The first, where the emulator lists more than one address.
    private fun button(text: Int) = compose.onAllNodes(hasText(context.getString(text)) and hasAnyAncestor(hasTestTag(ShareConnectionActivity.SHARE_CONNECTION)))[0]

    private fun showPassword() = compose.onNode(hasContentDescription(context.getString(MaterialR.string.password_toggle_content_description)))

    private fun clip() = instrumentation.run {
        var clip: Pair<String, Boolean>? = null
        runOnMainSync {
            val primary = context.getSystemService<ClipboardManager>()!!.primaryClip!!
            clip = primary.getItemAt(0).text.toString() to (primary.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        }
        clip!!
    }

    @Test
    fun theCredentialsShowOnlyOnRequestAndLeaveOnlyAsSensitive() {
        ActivityScenario.launch(MainActivity::class.java).use {
            SystemClock.sleep(1_500)
            runBlocking { ApiUi.navigate("sharing") }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(ShareConnectionActivity.SHARE_CONNECTION)).fetchSemanticsNodes().isNotEmpty() }
            val share = resumed() as ShareConnectionActivity
            val password = DataStore.shareSecret
            assertTrue(password.isNotEmpty())
            assertFalse(shows(password))

            showPassword().performScrollTo().performClick()
            compose.waitUntil(5_000) { shows(password) }

            // A recreation hides it again: it is not kept.
            instrumentation.runOnMainSync { share.recreate() }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(ShareConnectionActivity.SHARE_PASSWORD)).fetchSemanticsNodes().isNotEmpty() }
            assertFalse(shows(password))

            button(R.string.action_export_clipboard).performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals("${Key.SHARE_USERNAME}:$password" to true, clip())

            // A new password replaces the old one, shown once asked for.
            button(R.string.share_connection_regenerate).performScrollTo().performClick()
            compose.waitForIdle()
            assertNotEquals(password, DataStore.shareSecret)
            showPassword().performScrollTo().performClick()
            compose.waitUntil(5_000) { shows(DataStore.shareSecret) }
        }
    }

    // The emulator has a network address, so the screen lists one.
    @Test
    fun aCodeOpensInASecureWindowAndALinkLeavesOnlyAsSensitive() {
        ActivityScenario.launch(ShareConnectionActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(context.getString(R.string.share_connection_copy_link))).fetchSemanticsNodes().isNotEmpty() }
            button(R.string.share_connection_copy_link).performScrollTo().performClick()
            compose.waitForIdle()
            val (link, sensitive) = clip()
            assertTrue(sensitive)
            assertTrue(link, link.contains(DataStore.shareSecret))

            button(R.string.share_qr_nfc).performScrollTo().performClick()
            instrumentation.waitForIdleSync()
            SystemClock.sleep(1_000)
            scenario.onActivity {
                val code = codeIn(it)
                assertNotNull(code)
                val flags = code!!.dialog!!.window!!.attributes.flags
                assertTrue(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
            // Restored without its link, the code closes.
            scenario.recreate()
            instrumentation.waitForIdleSync()
            SystemClock.sleep(1_000)
            scenario.onActivity { assertNull(codeIn(it)?.takeIf { code -> code.dialog?.isShowing == true }) }
        }
    }

    @Test
    fun theSwitchSaysWhetherSharingIsOn() {
        ActivityScenario.launch(ShareConnectionActivity::class.java).use {
            compose.onNodeWithTag(ShareConnectionActivity.SHARE_CONNECTION).assertIsDisplayed()
            compose.onNode(isToggleable() and hasText(context.getString(R.string.share_connection)) and hasAnyAncestor(hasTestTag(ShareConnectionActivity.SHARE_CONNECTION)))
                .assert(if (DataStore.allowAccess) isOn() else isOff())
        }
    }

    private fun codeIn(activity: FragmentActivity) = activity.supportFragmentManager.fragments.filterIsInstance<QRCodeDialog>().firstOrNull()

    private fun resumed(): Any? {
        var activity: Any? = null
        instrumentation.runOnMainSync { activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }
        return activity
    }
}
