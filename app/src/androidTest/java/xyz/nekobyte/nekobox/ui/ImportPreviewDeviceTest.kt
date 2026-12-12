package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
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
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.group.ImportPreview
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.compose.APP_BAR
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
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
            // Home's Add sheet: Import from clipboard.
            compose.onShownNode(hasContentDescription(context.getString(R.string.add))).performClick()
            compose.onNodeWithText(context.getString(R.string.action_import)).performClick()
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
            val shown = resumed() as ImportPreviewActivity
            instrumentation.runOnMainSync { shown.recreate() }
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

    // A subscription or routing link delivered to the running Home is offered again by a recreation before it is answered,
    // and not after.
    @Test
    fun warmLinkOffersSurviveRecreationUntilAnswered() {
        val subscriptionName = "warm-subscription-$mark"
        val subscription = Uri.parse("sn://subscription?url=${Uri.encode("https://sub.example.invalid/$mark")}&name=${Uri.encode(subscriptionName)}")
        val json = """{"Name":"warm-routing-$mark","DirectSites":["geosite:cn"]}"""
        val routing = RoutingProfiles.parse("happ://routing/onadd/" + Base64.encodeToString(json.toByteArray(), Base64.NO_WRAP))!!
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            for ((link, shown) in listOf(subscription to subscriptionName, Uri.parse(routing.toLink()) to routing.name)) {
                context.startActivity(Intent(Intent.ACTION_VIEW, link, context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                await("the offer of $shown") { dialogShows(shown) }
                scenario.recreate()
                await("the offer again after recreation") { dialogShows(shown) }
                answer(cancel = true)
                await("the offer to close") { !dialogShows(shown) }
                scenario.recreate()
                settle()
                assertFalse(dialogShows(shown))
            }
        }
        assertTrue(ProfileDatabase.groupDao.allGroups().none { it.name == subscriptionName })
    }

    // Two profile links queued behind a subscription question open one preview at a time, in order: the second waits until
    // the first preview returns.
    @Test
    fun queuedProfileLinksOpenOnePreviewAtATime() {
        val subscriptionName = "queued-subscription-$mark"
        fun send(link: String) = context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link), context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun previews() = onMain { Stage.values().filter { it != Stage.DESTROYED }.flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }.filterIsInstance<ImportPreviewActivity>().distinct() }
        fun awaitRow(name: String, after: Activity? = null) {
            await("the preview of $name") { resumed().let { it is ImportPreviewActivity && it !== after } }
            compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag(IMPORT_ROW) and hasText(name)).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            send("sn://subscription?url=${Uri.encode("https://sub.example.invalid/$mark")}&name=${Uri.encode(subscriptionName)}")
            await("the subscription question") { dialogShows(subscriptionName) }
            send("socks5://192.0.2.36:1080#first-$mark")
            send("socks5://192.0.2.37:1080#second-$mark")
            settle()
            assertTrue(previews().isEmpty())
            answer(cancel = true)
            awaitRow("first-$mark")
            settle()
            assertEquals(1, previews().size)
            assertTrue(compose.onAllNodes(hasTestTag(IMPORT_ROW) and hasText("second-$mark")).fetchSemanticsNodes().isEmpty())
            // Closed, the first preview lets the second open.
            val first = resumed()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            awaitRow("second-$mark", after = first)
            // The first one, closed, ends; only the second stays.
            await("one preview") { previews().size == 1 }
            compose.onNodeWithTag(IMPORT_CONFIRM).performClick()
            await("Home") { resumed() is MainActivity }
            await("the message") { snackbar(scenario) == context.resources.getQuantityString(R.plurals.added_to, 1, 1, groupName) }
            assertEquals(listOf("stored-$mark", "second-$mark"), names())
            settle()
            assertTrue(previews().isEmpty())
        }
        assertTrue(ProfileDatabase.groupDao.allGroups().none { it.name == subscriptionName })
    }

    // A link whose error is dismissed is answered: a recreated Home does not show the error again.
    @Test
    fun aDismissedLinkErrorDoesNotComeBack() {
        val error = context.getString(R.string.routing_profile_import_invalid)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("sn://routing/not-a-profile-$mark"), context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await("the error") { dialogShows(error) }
            answer(cancel = false)
            await("the error to close") { !dialogShows(error) }
            scenario.recreate()
            settle()
            assertFalse(dialogShows(error))
        }
    }

    // Picked QR codes with a profile and two subscriptions: the scanner, recreated by a rotation under the open preview,
    // still opens both subscription offers after the import, and Home shows them one at a time, the unanswered one again
    // after its own recreation.
    @Test
    fun pickedSubscriptionsSurviveARotationUnderThePreview() {
        val first = "picked-subscription-a-$mark"
        val second = "picked-subscription-b-$mark"
        fun subscription(name: String) = "sn://subscription?url=${Uri.encode("https://sub.example.invalid/$name")}&name=${Uri.encode(name)}"
        val codes = listOf("socks5://192.0.2.35:1080#picked-$mark", subscription(first), subscription(second)).mapIndexed { index, text -> qr(text, "import-code-$index.png") }
        try {
            // Started on its own, not through a scenario: it is recreated under the preview and ends itself.
            context.startActivity(Intent(context, ScannerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await("the scanner") { resumed() is ScannerActivity }
            settle()
            val scanner = resumed() as ScannerActivity
            val picker = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent) = if (intent.action == Intent.ACTION_GET_CONTENT) {
                    val clip = ClipData.newRawUri(null, codes[0]).apply { codes.drop(1).forEach { addItem(ClipData.Item(it)) } }
                    Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().apply { clipData = clip })
                } else {
                    null
                }
            }
            instrumentation.addMonitor(picker)
            try {
                compose.onNode(hasContentDescription(context.getString(R.string.action_import_file)) and hasAnyAncestor(hasTestTag(APP_BAR) or hasTestTag(GLASS_BAR))).performClick()
                awaitPreview()
            } finally {
                instrumentation.removeMonitor(picker)
            }
            row("picked-$mark").assertIsOn()
            // A rotation recreates the scanner under the preview.
            instrumentation.runOnMainSync { scanner.recreate() }
            await("the recreated scanner") { scanners().any { it !== scanner } }
            awaitPreview()
            compose.onNodeWithTag(IMPORT_CONFIRM).performClick()
            // One offer at a time, in order: the first, cancelled; then the second, which a recreated Home shows again until
            // it is answered.
            await("the first offer") { dialogShows(first) }
            assertFalse(dialogShows(second))
            answer(cancel = true)
            await("the second offer") { dialogShows(second) }
            await("the scanner to end") { scanners().isEmpty() }
            val home = resumed() as MainActivity
            instrumentation.runOnMainSync { home.recreate() }
            await("the recreated Home") { resumed().let { it is MainActivity && it !== home } }
            await("the second offer again") { dialogShows(second) }
            assertFalse(dialogShows(first))
            answer(cancel = true)
            await("the offer to close") { !dialogShows(second) }
            val answeredHome = resumed() as MainActivity
            instrumentation.runOnMainSync { answeredHome.recreate() }
            await("Home recreated again") { resumed().let { it is MainActivity && it !== answeredHome } }
            settle()
            assertFalse(dialogShows(first) || dialogShows(second))
            // Home, which the offers opened, closes as a scenario's would.
            resumed()?.let { last -> instrumentation.runOnMainSync { last.finish() } }
            assertEquals(listOf("stored-$mark", "picked-$mark"), names())
        } finally {
            codes.forEach { File(it.path!!).delete() }
        }
    }

    // Every scanner alive, whatever its stage.
    private fun scanners() = onMain {
        Stage.values().filter { it != Stage.DESTROYED }.flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }.filterIsInstance<ScannerActivity>().distinct()
    }

    private fun qr(text: String, name: String): Uri {
        val file = File(context.cacheDir, name)
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 600, 600)
        Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until 600) for (y in 0 until 600) setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
        }.compress(Bitmap.CompressFormat.PNG, 100, file.outputStream())
        return Uri.fromFile(file)
    }

    private fun dialogShows(text: String) = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)?.isNotEmpty() == true

    // Taps the shown dialog's Cancel, or its positive button.
    private fun answer(cancel: Boolean) {
        val id = if (cancel) "android:id/button2" else "android:id/button1"
        instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId(id).single().performAction(AccessibilityNodeInfo.ACTION_CLICK)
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
                Look("light", Theme.DYNAMIC, 2, false),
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
