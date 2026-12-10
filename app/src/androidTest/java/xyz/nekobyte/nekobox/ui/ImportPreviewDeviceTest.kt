package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.group.ImportPreview
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.utils.Theme
import java.io.File

/**
 * The import preview from Home and from a link: the target group's profiles and repeats come unticked, what is ticked
 * survives a recreation and is what Import stores, Home says where it went, and closing stores nothing. Fixtures carry
 * this run's mark and are removed afterwards. Screenshots go to files/import-shots on external storage.
 */
@RunWith(AndroidJUnit4::class)
class ImportPreviewDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val shots = File(context.getExternalFilesDir(null), "import-shots").apply { mkdirs() }
    private val pending = File(context.noBackupFilesDir, "import-pending")
    private val mark = System.nanoTime().toString()
    private val groupName = "Import test $mark"
    private var group = 0L
    private var savedGroup = 0L

    @Before
    fun setUp() {
        savedGroup = DataStore.selectedGroup
        group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = groupName, userOrder = 1_000_000L))
        // As a link of the same server would store it.
        val stored = runBlocking { RawUpdater.parseRaw("socks5://192.0.2.31:1080#stored-$mark") }!!.single()
        ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group, userOrder = 1L).putBean(stored.applyDefaultValues()))
        DataStore.selectedGroup = group
    }

    @After
    fun tearDown() {
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
        DataStore.selectedGroup = savedGroup
    }

    private fun names() = ProfileDatabase.proxyDao.getByGroup(group).map { it.displayName() }

    // The row of [name], whose second line names [reason] when there is one.
    private fun row(name: String, reason: String? = null) = compose.onNode(hasTestTag(IMPORT_ROW) and hasText(name) and (reason?.let { hasText(it, substring = true) } ?: hasTestTag(IMPORT_ROW)))

    @Test
    fun homePasteImportsWhatIsTickedAndSaysWhereItWent() {
        val waiting = pending.list().orEmpty().toSet()
        NekoBox.trySetPrimaryClip(
            listOf(
                "socks5://192.0.2.31:1080#stored-again-$mark",
                "socks5://192.0.2.32:1080#b-$mark",
                "socks5://192.0.2.32:1080#b-again-$mark",
                "socks5://192.0.2.33:1080#c-$mark",
            ).joinToString("\n"),
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            scenario.onActivity { (it.supportFragmentManager.findFragmentByTag(ConfigurationFragment::class.java.name) as ConfigurationFragment).run { onMenuItemClick(toolbar.menu.findItem(R.id.action_import_clipboard)) } }
            awaitPreview()
            shoot("home-paste.png")
            compose.onNodeWithText(context.resources.getQuantityString(R.plurals.import_preview_duplicates, 2, 2)).assertExists()
            row("stored-again-$mark", context.getString(R.string.import_preview_in_group, groupName)).assertIsOff()
            row("b-$mark").assertIsOn()
            row("b-again-$mark", context.getString(R.string.import_preview_repeated)).assertIsOff()
            row("c-$mark").assertIsOn()

            // None ticked, nothing to import; all of them, four.
            compose.onNodeWithText(context.getString(R.string.import_preview_select_none)).performClick()
            compose.onNodeWithTag(IMPORT_CONFIRM).assertIsNotEnabled()
            compose.onNodeWithText(context.getString(R.string.import_preview_select_all)).performClick()
            compose.onNodeWithText(context.resources.getQuantityString(R.plurals.import_preview_import, 4, 4)).assertExists()

            // A ticked duplicate imports as a new profile; an unticked one stays out. A recreation keeps the ticks.
            row("b-again-$mark").performClick()
            row("c-$mark").performClick()
            instrumentation.runOnMainSync { preview().recreate() }
            awaitPreview()
            row("stored-again-$mark").assertIsOn()
            row("b-again-$mark").assertIsOff()
            row("c-$mark").assertIsOff()
            compose.onNodeWithTag(IMPORT_CONFIRM).performClick()

            await("Home") { resumed() is MainActivity }
            await("the message") { snackbar(scenario) == context.resources.getQuantityString(R.plurals.added_to, 2, 2, groupName) }
            assertEquals(listOf("stored-$mark", "stored-again-$mark", "b-$mark"), names())
            assertEquals(waiting, pending.list().orEmpty().toSet())
        }
    }

    // A profile link opens the same preview; closing it stores nothing and leaves nothing waiting.
    @Test
    fun aLinkPreviewClosedStoresNothing() {
        val waiting = pending.list().orEmpty().toSet()
        val link = Uri.parse("socks5://192.0.2.34:1080#link-$mark")
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(link)).use {
            awaitPreview()
            shoot("link.png")
            row("link-$mark").assertIsOn()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            await("Home") { resumed() is MainActivity }
            assertEquals(listOf("stored-$mark"), names())
            await("the waiting profiles to go") { pending.list().orEmpty().toSet() == waiting }
        }
    }

    // The preview of a parse with dropped sections, in the screenshot palettes, glass off and on; closed, it leaves
    // nothing waiting.
    @Test
    fun thePreviewInEachLook() {
        val saved = listOf(DataStore.appTheme, DataStore.nightTheme)
        val savedYou = DataStore.materialYou
        val savedGlass = DataStore.liquidGlass
        val waiting = pending.list().orEmpty().toSet()
        val parsed = runBlocking {
            RawUpdater.parseImport(
                """
                {"dns": {"servers": []}, "outbounds": [
                  {"type": "socks", "tag": "stored-again-$mark", "server": "192.0.2.31", "server_port": 1080},
                  {"type": "socks", "tag": "b-$mark", "server": "192.0.2.32", "server_port": 1080},
                  {"type": "socks", "tag": "b-again-$mark", "server": "192.0.2.32", "server_port": 1080},
                  {"type": "socks", "tag": "c-$mark", "server": "192.0.2.33", "server_port": 1080},
                  {"type": "direct"}],
                 "route": {"rules": []}}
                """.trimIndent(),
            )
        }!!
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
                Look("light", Theme.PINK, 2, false),
                Look("dark", Theme.DARK_HIGH_CONTRAST, 1, false),
                Look("amoled", Theme.AMOLED, 1, false),
                Look("nord-material-you", Theme.NORD, 1, true),
            )) {
                for (glass in listOf(false, true)) {
                    look(theme, night, materialYou, glass)
                    val intent = ImportPreviewActivity.intent(context, parsed.proxies, ImportPreviewActivity.describe(context, ImportPreview.of(parsed)))
                    ActivityScenario.launch<ImportPreviewActivity>(intent).use {
                        awaitPreview()
                        shoot("preview-$name-glass-${if (glass) "on" else "off"}.png")
                    }
                }
            }
        } finally {
            look(saved[0], saved[1], savedYou, savedGlass)
        }
        await("the waiting profiles to go") { pending.list().orEmpty().toSet() == waiting }
        assertEquals(listOf("stored-$mark"), names())
    }

    private data class Look(val name: String, val theme: Int, val night: Int, val materialYou: Boolean)

    private fun preview() = resumed() as ImportPreviewActivity

    private fun awaitPreview() {
        await("the preview") { resumed() is ImportPreviewActivity }
        try {
            compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag(IMPORT_ROW)).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("No rows in:\n" + compose.onAllNodes(isRoot(), useUnmergedTree = true).printToString(), e)
        }
    }

    private fun resumed() = onMain { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }

    private fun snackbar(scenario: ActivityScenario<MainActivity>): String? {
        var text: String? = null
        scenario.onActivity { text = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
        return text
    }

    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return value!!.getOrThrow()
    }

    private fun shoot(name: String) {
        compose.waitForIdle()
        settle()
        File(shots, name).outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_500)
        instrumentation.waitForIdleSync()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }
}
