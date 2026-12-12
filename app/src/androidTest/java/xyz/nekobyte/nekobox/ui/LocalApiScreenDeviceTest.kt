package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.LocalApiAccess
import java.io.File
import com.google.android.material.R as MaterialR

/**
 * The Local API screen in Compose: the switch turns the API on with a port shown under it, the token stays masked until
 * its button shows it, Replace token asks first and masks the new token, and the switch turns the API off again. It runs
 * only where the API has no file yet, and removes only the file it made.
 */
@RunWith(AndroidJUnit4::class)
class LocalApiScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val file = File(context.noBackupFilesDir, "local-api.json")
    private var ours = false

    @Before
    fun setUp() {
        // An existing token is someone's: the test leaves it alone.
        assumeFalse("the Local API already has a config", file.exists())
        ours = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @After
    fun tearDown() {
        if (!ours) return
        file.delete()
        LocalApiAccess.sync(context)
    }

    private val switch get() = compose.onNode(hasText(context.getString(R.string.local_api_title)) and isToggleable())
    private val token get() = compose.onNodeWithTag(LOCAL_API_TOKEN)
    private val masked = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
    private val replaceRow get() = compose.onNode(hasText(context.getString(R.string.local_api_rotate)) and hasText(context.getString(R.string.local_api_rotate_summary)))

    private fun stored() = LocalApiAccess.read(context)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!condition()) {
            assertTrue(what, SystemClock.uptimeMillis() < end)
            compose.waitForIdle()
            SystemClock.sleep(100)
        }
    }

    @Test
    fun theTokenShowsOnlyOnRequestAndReplaceTokenAsksFirst() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitForIdle()
            scenario.onActivity { it.show(Destination.LocalApi) }
            compose.waitForIdle()
            switch.assertIsOff()
            token.assertDoesNotExist()

            switch.performClick()
            waitFor("the API turns on") { stored()?.enabled == true }
            val first = stored()!!
            waitFor("the port shows") { runCatching { compose.onNode(hasText(context.getString(R.string.local_api_listening, first.port))).assertExists() }.isSuccess }
            switch.assertIsOn()
            token.assert(masked)
            compose.onNode(hasText(first.token, substring = true)).assertDoesNotExist()

            val show = hasContentDescription(context.getString(MaterialR.string.password_toggle_content_description))
            compose.onNode(show).performClick()
            compose.onNode(hasText(first.token)).assertExists()

            replaceRow.performClick()
            compose.onNode(hasText(context.getString(R.string.local_api_rotate_warning))).assertExists()
            // Cancel keeps the token.
            compose.onNode(hasText(context.getString(android.R.string.cancel))).performClick()
            compose.waitForIdle()
            assertEquals(first.token, stored()!!.token)

            replaceRow.performClick()
            compose.onNode(hasText(context.getString(R.string.local_api_rotate)) and hasClickAction() and !hasText(context.getString(R.string.local_api_rotate_summary))).performClick()
            waitFor("a new token") { stored()?.token != first.token }
            assertEquals(first.port, stored()!!.port)
            // The new token is masked again.
            waitFor("the new token masked") { runCatching { token.assert(masked) }.isSuccess }
            compose.onNode(hasText(stored()!!.token)).assertDoesNotExist()
            assertNotEquals(first.token, stored()!!.token)

            switch.performClick()
            waitFor("the API turns off") { stored()?.enabled == false }
            waitFor("the token rows go") { runCatching { token.assertDoesNotExist() }.isSuccess }
        }
    }
}
