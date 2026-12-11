package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.socks.toUri
import xyz.nekobyte.nekobox.ui.compose.APP_BAR
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
import java.io.File
import java.util.UUID

/**
 * The scanner in Compose: the camera view under its viewfinder and hint, Close and Import from file in the bar; a picked
 * picture of a code imports its profile through the import preview and closes the scanner, and a picture without one
 * leaves it open.
 */
@RunWith(AndroidJUnit4::class)
class ScannerDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // This run's own profile name and pictures.
    private val name = "Scanner test " + UUID.randomUUID().toString().substring(0, 8)
    private val code = File(context.cacheDir, "scanner-code.png")
    private val blank = File(context.cacheDir, "scanner-blank.png")

    @After
    fun tearDown() {
        for (profile in imported()) ProfileDatabase.proxyDao.deleteById(profile.id)
        code.delete()
        blank.delete()
    }

    private fun imported() = ProfileDatabase.groupDao.allGroups().flatMap { ProfileDatabase.proxyDao.getByGroup(it.id) }.filter { it.displayName() == name }

    private fun barButton(description: Int) = compose.onNode(hasContentDescription(context.getString(description)) and hasAnyAncestor(hasTestTag(APP_BAR) or hasTestTag(GLASS_BAR)))

    @Test
    fun aPictureOfACodeImportsItsProfileAndClosesTheScanner() {
        val link = SOCKSBean().apply {
            serverAddress = "192.0.2.10"
            serverPort = 1080
            name = this@ScannerDeviceTest.name
            initializeDefaultValues()
        }.toUri()
        picture(code, link)
        ActivityScenario.launch(ScannerActivity::class.java).use { scenario ->
            compose.onNodeWithTag(ScannerActivity.SCANNER).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.scan_qr_hint)).assertIsDisplayed()
            barButton(R.string.close).assertIsDisplayed()
            withPickedFile(Uri.fromFile(code)) { barButton(R.string.action_import_file).performClick() }
            // Its profile goes through the import preview.
            await("the import preview") { resumed() is ImportPreviewActivity }
            compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag(IMPORT_ROW)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(IMPORT_CONFIRM).performClick()
            await("the import") { imported().size == 1 }
            await("the scanner to close") { scenario.state == Lifecycle.State.DESTROYED }
        }
        assertEquals(link.substringBefore("#"), imported().single().requireBean().let { it as SOCKSBean }.toUri().substringBefore("#"))
    }

    @Test
    fun aPictureWithoutACodeLeavesTheScannerOpen() {
        picture(blank, null)
        ActivityScenario.launch(ScannerActivity::class.java).use { scenario ->
            compose.onNodeWithTag(ScannerActivity.SCANNER).assertIsDisplayed()
            withPickedFile(Uri.fromFile(blank)) { barButton(R.string.action_import_file).performClick() }
            SystemClock.sleep(3_000)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            assertTrue(imported().isEmpty())
            // Close leaves.
            barButton(R.string.close).performClick()
            await("the scanner to close") { scenario.state == Lifecycle.State.DESTROYED }
        }
    }

    // A white picture, with the QR code of [text] when there is one.
    private fun picture(file: File, text: String?) {
        val matrix = text?.let { QRCodeWriter().encode(it, BarcodeFormat.QR_CODE, 600, 600) }
        Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until 600) for (y in 0 until 600) setPixel(x, y, if (matrix?.get(x, y) == true) Color.BLACK else Color.WHITE)
        }.compress(Bitmap.CompressFormat.PNG, 100, file.outputStream())
    }

    private fun withPickedFile(uri: Uri, pick: () -> Unit) {
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent) = if (intent.action == Intent.ACTION_GET_CONTENT) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri)) else null
        }
        instrumentation.addMonitor(picker)
        try {
            pick()
            instrumentation.waitForIdleSync()
            SystemClock.sleep(1_500)
        } finally {
            instrumentation.removeMonitor(picker)
        }
    }

    private fun resumed(): Activity? {
        var activity: Activity? = null
        instrumentation.runOnMainSync { activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }
        return activity
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }
}
