package xyz.nekobyte.nekobox.ui

import android.os.Build
import android.os.SystemClock
import android.widget.TextView
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.RuleEntity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A WebDAV round trip through the Backup screen against a real HTTPS server: Back up to WebDAV with a password makes the
 * folder and uploads an encrypted backup; Restore from WebDAV lists it, the picked one downloads, opens with the password
 * and restores the routing rules it holds. Opt-in, on a disposable emulator whose system trusts the server's certificate:
 * `-e webdavServer https://… -e webdavUser … -e webdavPassword …` (compose/p5/scripts/webdav-check.sh).
 */
@RunWith(AndroidJUnit4::class)
class WebDAVBackupDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val password = "webdav test passphrase"

    @Test
    fun aBackupGoesToWebDAVAndComesBackThroughTheScreen() {
        val server = arguments.getString("webdavServer")
        assumeTrue(server != null)
        assumeTrue(Build.MODEL.contains("sdk_gphone") || Build.FINGERPRINT.startsWith("generic"))
        val saved = listOf(DataStore.webdavServer, DataStore.webdavUsername, DataStore.webdavPassword, DataStore.configurationStore.getString(Key.WEBDAV_PATH))
        val rule = ProfileDatabase.rulesDao.createRule(RuleEntity(name = "WebDAV backup rule", domains = "example.org", userOrder = 1_000_002L))
        val restarts = CountDownLatch(1)
        BackupFragment.restartAfterRestore = {
            BackupRecovery.restartPending = false
            restarts.countDown()
        }
        try {
            DataStore.webdavServer = server
            DataStore.webdavUsername = arguments.getString("webdavUser")
            DataStore.webdavPassword = arguments.getString("webdavPassword")
            // A folder of its own: the first upload makes it.
            DataStore.webdavPath = "nekobox-test-" + SystemClock.elapsedRealtime()
            runBlocking { DataStore.configurationStore.awaitWrites() }

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.displayFragmentWithId(R.id.nav_backup) }
                awaitNode(hasText(context.getString(R.string.backup_webdav)))

                // Upload, encrypted.
                button(R.string.backup_to_webdav).performScrollTo().performClick()
                awaitNode(hasText(context.getString(R.string.backup_password_advice)))
                compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.backup_password_hint))).performTextReplacement(password)
                compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.backup_password_repeat))).performTextReplacement(password)
                button(android.R.string.ok).performClick()
                awaitSnackbar(scenario, context.getString(R.string.webdav_backup_success))
                ProfileDatabase.rulesDao.deleteById(rule)
                assertFalse(ruleNames().contains("WebDAV backup rule"))

                // List, pick, open with the password, restore only the rules.
                button(R.string.restore_from_webdav).performScrollTo().performClick()
                val backup = hasText("nekobox_backup_", substring = true) and hasText(".json", substring = true) and hasClickAction()
                awaitNode(backup)
                compose.onAllNodes(backup)[0].performClick()
                awaitNode(hasText(context.getString(R.string.backup_open_message)))
                compose.onNode(hasSetTextAction()).performTextReplacement(password)
                button(android.R.string.ok).performClick()
                awaitNode(hasText(context.getString(R.string.backup_rules) + " (", substring = true))
                compose.onNode(hasText(context.getString(R.string.backup_groups_and_configurations) + " (", substring = true) and isToggleable()).performClick()
                compose.onNode(hasText(context.getString(R.string.backup_settings) + " (", substring = true) and isToggleable()).performClick()
                button(R.string.backup_import).performClick()
                assertTrue(restarts.await(60, TimeUnit.SECONDS))
                assertTrue(ruleNames().contains("WebDAV backup rule"))
            }
        } finally {
            BackupFragment.restartAfterRestore = ::triggerFullRestart
            BackupRecovery.restartPending = false
            ProfileDatabase.rulesDao.allRules().filter { it.name == "WebDAV backup rule" }.forEach { ProfileDatabase.rulesDao.deleteById(it.id) }
            DataStore.webdavServer = saved[0]
            DataStore.webdavUsername = saved[1]
            DataStore.webdavPassword = saved[2]
            DataStore.webdavPath = saved[3]
        }
    }

    private fun ruleNames() = ProfileDatabase.rulesDao.allRules().map { it.name }

    private fun button(text: Int) = compose.onNode(hasText(context.getString(text)) and hasClickAction())

    /** Waits until a node, such as one of a dialog, matches [matcher]. */
    private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(60_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    /** Waits for the snackbar that says [text]. */
    private fun awaitSnackbar(scenario: ActivityScenario<MainActivity>, text: String) {
        val deadline = SystemClock.uptimeMillis() + 60_000
        while (true) {
            var shown: String? = null
            scenario.onActivity { shown = it.window.decorView.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
            if (shown == text) return
            assertTrue("Timed out waiting for $text, last: $shown", SystemClock.uptimeMillis() < deadline)
            Thread.sleep(100)
        }
    }
}
