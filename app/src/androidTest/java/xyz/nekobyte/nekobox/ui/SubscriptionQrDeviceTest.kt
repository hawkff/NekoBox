package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.widget.NeonQrView
import xyz.nekobyte.nekobox.widget.SubscriptionQrDialog
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** A subscription's card draws its link as a code that reads back, says who can use it, and copies the link on a tap. */
@RunWith(AndroidJUnit4::class)
class SubscriptionQrDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val link = "https://sub.example.com/api/v1/client/subscribe?token=0123456789abcdef0123456789abcdef"

    // The card reads the link from the stored group: this run's own, removed afterwards.
    private var group = 0L

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        // Straight into the database: through the group manager a new subscription would start updating.
        group = ProfileDatabase.groupDao.createGroup(
            ProxyGroup(name = "QR test ${UUID.randomUUID().toString().substring(0, 8)}", type = GroupType.SUBSCRIPTION, userOrder = 1_000_000L).apply {
                subscription = SubscriptionBean().applyDefaultValues().apply { link = this@SubscriptionQrDeviceTest.link }
            },
        )
    }

    @After
    fun tearDown() {
        ProfileDatabase.groupDao.deleteById(group)
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_200)
        instrumentation.waitForIdleSync()
    }

    @Test
    fun theCardDrawsTheLinkAsACodeThatReadsBack() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            scenario.onActivity { SubscriptionQrDialog(group, "Night city").show(it.supportFragmentManager, "qr") }
            settle()
            var read = ""
            var warning = ""
            var description = ""
            scenario.onActivity { activity ->
                val root = (activity.supportFragmentManager.findFragmentByTag("qr") as SubscriptionQrDialog).requireView()
                val code = root.findViewById<NeonQrView>(R.id.code)
                // The view as it draws on screen, read the way a scanner reads it.
                val bitmap = Bitmap.createBitmap(code.width, code.height, Bitmap.Config.ARGB_8888)
                code.draw(Canvas(bitmap))
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                read = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels)))).text
                warning = root.findViewById<TextView>(R.id.warning).text.toString()
                description = code.contentDescription.toString()
            }
            assertEquals(link, read)
            assertEquals(context.getString(R.string.subscription_qr_warning), warning)
            assertTrue("a screen reader hears whose link it is: $description", "Night city" in description)
        }
    }

    @Test
    fun aTapOnTheCodeCopiesTheLinkAsSensitive() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            NekoBox.trySetPrimaryClip("before")
            scenario.onActivity { SubscriptionQrDialog(group, "Night city").show(it.supportFragmentManager, "qr") }
            settle()
            var code: NeonQrView? = null
            var role = ""
            var label = ""
            var focusable = false
            scenario.onActivity { activity ->
                code = (activity.supportFragmentManager.findFragmentByTag("qr") as SubscriptionQrDialog).requireView().findViewById(R.id.code)
                val info = code!!.createAccessibilityNodeInfo()
                role = info.className.toString()
                focusable = code!!.isFocusable
                label = info.actionList.single { it.id == AccessibilityNodeInfo.ACTION_CLICK }.label.toString()
            }
            // A toast confirms the copy before Android 13, which confirms it itself from then on; no snackbar shows behind the dialog.
            val message = context.getString(R.string.subscription_link_copied)
            val toasted = AtomicBoolean(false)
            instrumentation.uiAutomation.setOnAccessibilityEventListener { event ->
                if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && event.text.any { it.toString() == message }) toasted.set(true)
            }
            instrumentation.runOnMainSync { code!!.performClick() }
            instrumentation.waitForIdleSync()
            var snackbar: View? = null
            scenario.onActivity { snackbar = it.findViewById(com.google.android.material.R.id.snackbar_text) }
            assertNull("no snackbar behind the dialog", snackbar)
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (!toasted.get() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            instrumentation.uiAutomation.setOnAccessibilityEventListener(null)
            var clip: Pair<String?, Boolean>? = null
            scenario.onActivity { activity ->
                clip = activity.getSystemService(ClipboardManager::class.java).primaryClip?.let {
                    it.getItemAt(0).text?.toString() to (it.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                }
            }
            assertEquals(link to true, clip)
            assertEquals(Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU, toasted.get())
            assertEquals(Button::class.java.name, role)
            assertEquals(context.getString(R.string.subscription_qr_copy), label)
            assertTrue("a keyboard or D-pad reaches the code", focusable)
        }
    }
}
