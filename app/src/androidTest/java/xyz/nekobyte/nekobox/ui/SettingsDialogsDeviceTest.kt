package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore

/** Settings dialogs in a short window, with the keyboard open or the largest text: what they hold stays in reach. */
@RunWith(AndroidJUnit4::class)
class SettingsDialogsDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private fun keyboardShown() = instrumentation.uiAutomation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    /**
     * The app icon's warning, in a short window at the largest text, scrolls inside its dialog with its buttons in view.
     * Cancel changes nothing.
     */
    @Test
    fun theAppIconWarningScrollsInAShortWindowWithLargeText() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val override = Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        val fontScale = shell("settings get system font_scale").trim().takeIf { it.toFloatOrNull() != null }
        shell("wm size 1080x900")
        shell("settings put system font_scale 2.0")
        val before = LauncherIcon.current(context)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.displayFragmentWithId(R.id.nav_settings) }
                compose.waitForIdle()
                val appearance = hasText(context.getString(R.string.settings_appearance)) and hasClickAction()
                compose.onNode(hasTestTag(SETTINGS_LIST)).performScrollToNode(appearance)
                compose.onNode(appearance).performClick()
                compose.waitForIdle()
                val row = hasText(context.getString(R.string.launcher_icon)) and hasClickAction()
                compose.onNode(hasTestTag(SETTINGS_LIST)).performScrollToNode(row)
                compose.onNode(row).performClick()
                compose.waitForIdle()
                val other = hasText(context.getString(LauncherIcon.entries.first { it != before }.label)) and hasClickAction()
                compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(other)
                compose.onNode(other).performClick()
                compose.waitForIdle()
                // The warning outgrows the space left between the title and the buttons, and scrolls.
                val warning = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
                val range = warning.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                assertTrue("the warning fits, nothing to scroll", range.maxValue() > 0f)
                warning.performTouchInput { swipeUp() }
                compose.waitForIdle()
                assertTrue("the warning did not scroll", warning.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
                compose.onNode(hasText(context.getString(R.string.launcher_icon_change)) and hasClickAction()).assertIsDisplayed()
                compose.onNode(hasText(context.getString(android.R.string.cancel)) and hasClickAction()).assertIsDisplayed().performClick()
                compose.waitForIdle()
                assertEquals(before, LauncherIcon.current(context))
            }
        } finally {
            shell(if (override == null) "wm size reset" else "wm size $override")
            shell(if (fontScale == null) "settings delete system font_scale" else "settings put system font_scale $fontScale")
        }
    }

    @Test
    fun theConnectionTestsTimeoutIsInReachAboveTheKeyboard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val savedTimeout = DataStore.connectionTestTimeout
        val imeWithKeyboard = shell("settings get secure show_ime_with_hard_keyboard").trim()
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        // An override the device already had comes back afterwards.
        val override = Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        // A short window, as in a split screen, and the soft keyboard even with the emulator's hardware one.
        shell("wm size 1080x1300")
        shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.displayFragmentWithId(R.id.nav_settings) }
                compose.waitForIdle()
                val list = compose.onNode(hasTestTag(SETTINGS_LIST))
                list.performScrollToNode(hasText(context.getString(R.string.settings_advanced)) and hasClickAction())
                compose.onNode(hasText(context.getString(R.string.settings_advanced)) and hasClickAction()).performClick()
                compose.waitForIdle()
                val row = hasText(context.getString(R.string.connection_test_url)) and hasClickAction()
                compose.onNode(hasTestTag(SETTINGS_LIST)).performScrollToNode(row)
                compose.onNode(row).performClick()
                compose.waitForIdle()
                // The URL field takes the focus and the keyboard opens over the lower part of the window.
                compose.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))[0].performClick()
                var shown = false
                for (attempt in 1..30) {
                    shown = keyboardShown()
                    if (shown) break
                    Thread.sleep(200)
                }
                assertTrue("the keyboard did not open", shown)
                compose.waitForIdle()
                val timeout = hasText(context.getString(R.string.connection_test_timeout)) and hasSetTextAction()
                compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(timeout)
                compose.onNode(timeout).assertIsDisplayed().performTextReplacement("4500")
                compose.onNode(hasText(context.getString(android.R.string.ok)) and hasClickAction()).assertIsDisplayed().performClick()
                compose.waitForIdle()
                assertEquals(4500, DataStore.connectionTestTimeout)
            }
        } finally {
            DataStore.connectionTestTimeout = savedTimeout
            shell(if (override == null) "wm size reset" else "wm size $override")
            if (imeWithKeyboard == "null" || imeWithKeyboard.isEmpty()) shell("settings delete secure show_ime_with_hard_keyboard") else shell("settings put secure show_ime_with_hard_keyboard $imeWithKeyboard")
        }
    }
}
