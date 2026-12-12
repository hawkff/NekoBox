package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.SystemClock
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.bg.AutoBackupWorker
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.utils.Theme
import java.io.File

/**
 * The Backup screen in the drawer, the local API and the failure notification's way to it, and its password dialog:
 * what OK refuses, the risk tick for an unencrypted export, and a password that stays out of the saved state, is
 * cleared when the app leaves the screen and does not come back with a recreated screen; the sections an export takes,
 * and a Backup screen asked for again while it shows. The file picker is answered with Cancel, except in the sections
 * test, which exports to a file in the app's cache and deletes it.
 */
@RunWith(AndroidJUnit4::class)
class BackupScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val shots = File(context.getExternalFilesDir(null), "backup-shots").apply { mkdirs() }

    @Test
    fun theDrawerTheApiAndTheNotificationOpenBackup() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            runBlocking { ApiUi.navigate("backup") }
            awaitBackup(scenario)
            // The drawer's items are built once it opens or start-up settles.
            scenario.onActivity { it.openDrawer() }
            compose.waitUntil(5_000) { compose.drawerItems().isNotEmpty() }
            // Under Tools: Diagnostics, Share connection, Backup, checked while its screen shows.
            val items = compose.drawerItems()
            val diagnostics = context.getString(R.string.diagnostics)
            assertEquals(
                listOf(diagnostics, context.getString(R.string.share_connection), context.getString(R.string.backup)),
                items.map { it.label }.dropWhile { it != diagnostics }.take(3),
            )
            assertEquals(listOf(context.getString(R.string.backup)), items.filter { it.selected }.map { it.label })
            scenario.onActivity {
                it.closeDrawer()
                it.show(Destination.Home)
            }
            settle()
            scenario.onActivity { instrumentation.callActivityOnNewIntent(it, Intent(it, MainActivity::class.java).setAction(AutoBackupWorker.ACTION_OPEN_BACKUP)) }
            awaitBackup(scenario)
        }
    }

    // Two boxes unticked and Export tapped in one main-thread step: the export writes the routing rules alone; a visit to
    // another drawer screen ticks neither box again.
    @Test
    fun theSectionsToExportAreTheOnesLeftTicked() {
        fun section(name: Int) = compose.onNode(hasText(context.getString(name)) and isToggleable())
        val file = File(context.cacheDir, "backup-sections-test.json").apply { delete() }
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent) = if (intent.action == Intent.ACTION_CREATE_DOCUMENT) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(file))) else null
        }
        instrumentation.addMonitor(picker)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                settle()
                scenario.onActivity { it.show(Destination.Backup) }
                awaitBackup(scenario)
                val profiles = section(R.string.backup_groups_and_configurations).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                val settings = section(R.string.backup_settings).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                val export = compose.onNode(hasText(context.getString(R.string.action_export_file)) and hasClickAction()).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                // All before the screen draws again: neither the second box nor Export may start from a stale picture.
                scenario.onActivity {
                    profiles()
                    settings()
                    export()
                }
                awaitNode(hasText(context.getString(R.string.backup_password_advice)))
                val password = "sections test passphrase"
                compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.backup_password_hint))).performTextReplacement(password)
                compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.backup_password_repeat))).performTextReplacement(password)
                compose.onNode(hasText(context.getString(android.R.string.ok)) and hasClickAction()).performClick()
                var document: JSONObject? = null
                await("the exported file") {
                    document = runCatching { decryptBackup(JSONObject(file.readText()), password) }.getOrNull()
                    document != null
                }
                assertEquals(listOf("rules", "version"), document!!.keys().asSequence().sorted().toList())

                scenario.onActivity { it.show(Destination.Home) }
                settle()
                scenario.onActivity { it.show(Destination.Backup) }
                awaitBackup(scenario)
                section(R.string.backup_groups_and_configurations).assertIsOff()
                section(R.string.backup_rules).assertIsOn()
                section(R.string.backup_settings).assertIsOff()
            }
        } finally {
            instrumentation.removeMonitor(picker)
            file.delete()
        }
    }

    // The failure notification while Backup shows an export under way (its password dialog open): the same screen stays
    // and the export goes on to the file picker.
    @Test
    fun theNotificationKeepsTheBackupScreenAndItsExport() {
        val picker = object : Instrumentation.ActivityMonitor() {
            var asked = 0

            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CREATE_DOCUMENT) return null
                asked++
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(picker)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                settle()
                scenario.onActivity { it.show(Destination.Backup) }
                awaitBackup(scenario)
                openExport()
                var before: BackupFragment? = null
                var after: BackupFragment? = null
                scenario.onActivity {
                    before = it.currentScreen() as BackupFragment
                    instrumentation.callActivityOnNewIntent(it, Intent(it, MainActivity::class.java).setAction(AutoBackupWorker.ACTION_OPEN_BACKUP))
                    it.supportFragmentManager.executePendingTransactions()
                    after = it.currentScreen() as? BackupFragment
                }
                assertSame(before, after)
                settle()
                scenario.onActivity { assertSame(before, it.currentScreen()) }
                val password = "notification test passphrase"
                compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.backup_password_hint))).performTextReplacement(password)
                compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.backup_password_repeat))).performTextReplacement(password)
                compose.onNode(hasText(context.getString(android.R.string.ok)) and hasClickAction()).performClick()
                await("the file picker") { picker.asked == 1 }
            }
        } finally {
            instrumentation.removeMonitor(picker)
        }
    }

    @Test
    fun thePasswordDialogRefusesWhatItMustAndKeepsThePasswordNowhere() {
        val picker = object : Instrumentation.ActivityMonitor() {
            var asked = 0

            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CREATE_DOCUMENT) return null
                asked++
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(picker)
        val marker = "backup-password-marker-" + SystemClock.elapsedRealtime()
        val password = hasSetTextAction() and hasText(context.getString(R.string.backup_password_hint))
        val repeat = hasSetTextAction() and hasText(context.getString(R.string.backup_password_repeat))
        val ok = hasText(context.getString(android.R.string.ok)) and hasClickAction()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                settle()
                scenario.onActivity { it.show(Destination.Backup) }
                awaitBackup(scenario)
                shoot("screen.png")
                openExport()
                shoot("password.png")

                // Too short, then two that differ: told under the field, the dialog stays.
                compose.onNode(password).performTextReplacement("short")
                compose.onNode(ok).performClick()
                awaitNode(hasText(context.getString(R.string.backup_password_too_short)))
                compose.onNode(password).performTextReplacement(marker)
                compose.onNode(repeat).performTextReplacement("$marker-other")
                compose.onNode(ok).performClick()
                awaitNode(hasText(context.getString(R.string.backup_password_mismatch)))

                // Unencrypted needs the risk tick.
                compose.onNode(hasText(context.getString(R.string.backup_export_unencrypted))).performClick()
                compose.onNode(ok).performClick()
                awaitNode(hasText(context.getString(R.string.backup_unencrypted_risk_needed)))
                val risk = hasText(context.getString(R.string.backup_unencrypted_risk)) and isToggleable()
                compose.onNode(risk).assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, context.getString(R.string.backup_unencrypted_risk_needed)))
                shoot("risk-needed.png")
                // Ticked, the warning goes.
                compose.onNode(risk).performClick()
                compose.onNode(risk).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
                assertTrue(compose.onAllNodes(hasText(context.getString(R.string.backup_unencrypted_risk_needed))).fetchSemanticsNodes().isEmpty())
                compose.onNode(hasText(context.getString(R.string.backup_export_unencrypted))).performClick()
                assertEquals(0, picker.asked)

                // The typed password is in no saved state.
                compose.onNode(repeat).performTextReplacement(marker)
                assertEquals(marker.length, length(password))

                // Each field is revealed by its own button only.
                // Its click action, not a touch: the keyboard can still be moving the dialog.
                compose.onNode(eye(repeat)).performSemanticsAction(SemanticsActions.OnClick)
                compose.onNode(eye(repeat)).assertIsOn()
                compose.onNode(eye(password)).assertIsOff()
                assertEquals(marker, drawn(repeat))
                assertTrue(drawn(password).all { it == '\u2022' })
                var saved = ByteArray(0)
                scenario.onActivity { activity ->
                    val state = Bundle()
                    instrumentation.callActivityOnSaveInstanceState(activity, state)
                    saved = Parcel.obtain().run {
                        writeBundle(state)
                        marshall().also { recycle() }
                    }
                }
                assertFalse(String(saved, Charsets.UTF_16LE).contains(marker) || String(saved, Charsets.UTF_8).contains(marker))

                // Leaving the app clears both fields.
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitForIdle()
                assertEquals(0, length(password))
                assertEquals(0, length(repeat))
                // And masks them again.
                for (field in listOf(password, repeat)) compose.onNode(eye(field)).assertIsOff()
                compose.onNode(repeat).performTextReplacement(marker)
                assertEquals(marker.length, drawn(repeat).length)
                assertTrue(drawn(repeat).all { it == '\u2022' })

                // A recreated screen does not bring the dialog back.
                compose.onNode(password).performTextReplacement(marker)
                scenario.recreate()
                awaitBackup(scenario)
                assertTrue(compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty())

                // A good password reaches the file picker; Cancel there writes nothing.
                openExport()
                compose.onNode(password).performTextReplacement(marker)
                compose.onNode(repeat).performTextReplacement(marker)
                compose.onNode(ok).performClick()
                await("the file picker") { picker.asked == 1 }
                compose.waitForIdle()
                assertTrue(compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty())
            }
        } finally {
            instrumentation.removeMonitor(picker)
        }
    }

    // The screen in the screenshot palettes, glass off and on, at its top and scrolled to its end; with dark, glass off,
    // also the password dialog.
    @Test
    fun theBackupScreenInEachLook() {
        val saved = listOf(DataStore.appTheme, DataStore.nightTheme)
        val savedYou = DataStore.materialYou
        val savedGlass = DataStore.liquidGlass
        fun look(theme: Int, night: Int, materialYou: Boolean, glass: Boolean) {
            DataStore.appTheme = theme
            DataStore.nightTheme = night
            DataStore.materialYou = materialYou
            DataStore.liquidGlass = glass
            Theme.currentNightMode = -1
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(Theme.getNightMode()) }
        }
        try {
            for ((name, theme, night, materialYou) in listOf(
                Look("light", Theme.DYNAMIC, 2, false),
                Look("dark", Theme.DARK_HIGH_CONTRAST, 1, false),
                Look("amoled", Theme.AMOLED, 1, false),
                Look("nord-material-you", Theme.NORD, 1, true),
            )) {
                for (glass in listOf(false, true)) {
                    look(theme, night, materialYou, glass)
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        settle()
                        scenario.onActivity { it.show(Destination.Backup) }
                        awaitBackup(scenario)
                        val shot = "screen-$name-glass-${if (glass) "on" else "off"}"
                        shoot("$shot.png")
                        compose.onNode(hasText(context.getString(R.string.webdav_settings)) and hasClickAction()).performScrollTo()
                        shoot("$shot-end.png")
                        if (name == "dark" && !glass) {
                            compose.onNode(hasText(context.getString(R.string.action_export_file)) and hasClickAction()).performScrollTo()
                            openExport()
                            shoot("password-dialog.png")
                            compose.onNode(hasText(context.getString(android.R.string.cancel)) and hasClickAction()).performClick()
                        }
                    }
                }
            }
        } finally {
            look(saved[0], saved[1], savedYou, savedGlass)
        }
    }

    private data class Look(val name: String, val theme: Int, val night: Int, val materialYou: Boolean)

    // The text [field] draws: its own, or dots while it is masked.
    private fun drawn(field: SemanticsMatcher): String {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(field).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.first().layoutInput.text.text
    }

    // The button that shows or hides the text of [field].
    private fun eye(field: SemanticsMatcher) = isToggleable() and hasAnyAncestor(field)

    private fun openExport() {
        compose.onNode(hasText(context.getString(R.string.action_export_file)) and hasClickAction()).performClick()
        awaitNode(hasText(context.getString(R.string.backup_password_advice)))
    }

    // The text a field holds, as its length: a password field shows dots in place of it.
    private fun length(field: SemanticsMatcher) = compose.onNode(field).fetchSemanticsNode().config[SemanticsProperties.EditableText].text.length

    private fun awaitBackup(scenario: ActivityScenario<MainActivity>) {
        await("the Backup screen") {
            var shown = false
            scenario.onActivity { shown = it.currentScreen() is BackupFragment }
            shown
        }
        awaitNode(hasText(context.getString(R.string.backup_local)))
    }

    /** Waits until a node, such as one of a dialog, matches [matcher]. */
    private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(20_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    private fun shoot(name: String) {
        compose.waitForIdle()
        settle()
        File(shots, name).outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun settle() {
        // The rule's clock drives Compose: the shell shows a screen once it has caught up.
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_000)
        instrumentation.waitForIdleSync()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            // The rule's clock drives Compose: what the shell shows comes as it catches up.
            compose.waitForIdle()
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }
}
