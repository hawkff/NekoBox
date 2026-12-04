package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi

/**
 * The diagnostics hub in Compose, Tools' Network tab: each diagnostic shows its name and what it tells, and a tap opens
 * its screen; the local API opens Tools as `tools`.
 */
@RunWith(AndroidJUnit4::class)
class DiagnosticsHubDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun eachDiagnosticOpensItsScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            runBlocking { ApiUi.navigate("tools") }
            settle()
            scenario.onActivity { assertTrue(it.currentScreen() is ToolsFragment) }
            for ((title, summary, screen) in listOf(
                Triple(R.string.connection_check, R.string.connection_check_summary, ConnectionCheckActivity::class.java),
                Triple(R.string.stun_test, R.string.stun_test_summary, StunActivity::class.java),
            )) {
                val row = compose.onNode(hasText(context.getString(title)) and hasText(context.getString(summary)) and hasClickAction() and hasAnyAncestor(hasTestTag(DIAGNOSTICS_HUB)))
                row.assertIsDisplayed()
                assertEquals(screen.name, started { row.performClick() }?.component?.className)
            }
        }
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
}
