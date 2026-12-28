package xyz.nekobyte.nekobox.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.ContextThemeWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.widget.CheckCat.Pose

@RunWith(AndroidJUnit4::class)
class CheckCatArtDeviceTest {
    private val context = ContextThemeWrapper(InstrumentationRegistry.getInstrumentation().targetContext, R.style.Theme_NekoBox)
    private val art = CheckCatArt(context)
    private val bitmap = Bitmap.createBitmap(256, 136, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap).apply { translate(8f, 8f) }
    private val pixels = IntArray(bitmap.width * bitmap.height)

    private fun draw(pose: Pose, time: Float, tapAge: Float = Float.NaN, blinkOnly: Boolean = false) {
        bitmap.eraseColor(Color.TRANSPARENT)
        art.draw(canvas, pose, time, tapAge, blinkOnly)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    @Test
    fun earsTailAndPawsStayInsideTheViewport() {
        for (pose in Pose.entries) {
            for (i in 0..60) {
                val t = if (pose == Pose.RUNNING) i * CheckCatArt.STRIDE / 60 else i / 10f
                draw(pose, t, i % 12 * 0.05f)
                val outside = pixels.indices.any { index ->
                    pixels[index] != 0 && (index % bitmap.width !in 8..247 || index / bitmap.width !in 8..127)
                }
                assertFalse("$pose at $t", outside)
            }
        }
    }

    @Test
    fun pawsTouchDownBetweenFlights() {
        // Ignore the translucent shadow and the bowl.
        fun grounded(xs: IntRange) = xs.any { x -> Color.alpha(bitmap.getPixel(x + 8, 110 + 8)) > 180 }
        draw(Pose.WAITING, 0.18f)
        assertTrue(grounded(70..120))
        draw(Pose.WAITING, 0.18f, 0.205f)
        assertFalse(grounded(70..120))
        draw(Pose.RUNNING, 0f)
        assertFalse(grounded(40..195))
        draw(Pose.RUNNING, CheckCatArt.STRIDE / 4)
        assertTrue(grounded(120..170))
        draw(Pose.RUNNING, 3 * CheckCatArt.STRIDE / 4)
        assertTrue(grounded(60..115))
    }

    @Test
    fun aQuickCheckClearsTheBlinkBeforeShowingTheResult() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            // Without a window the cat holds still, as it does with animations off.
            val cat = CheckCat(context).apply { layout(0, 0, 240, 120) }
            fun frame(): IntArray {
                bitmap.eraseColor(Color.TRANSPARENT)
                cat.draw(canvas)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                return pixels.copyOf()
            }
            cat.pose = Pose.CONTENT
            val content = frame()
            cat.pose = Pose.WAITING
            val waiting = frame()
            cat.performClick()
            assertFalse(waiting.contentEquals(frame()))
            cat.pose = Pose.RUNNING
            cat.pose = Pose.CONTENT
            assertArrayEquals(content, frame())
        }
    }

    @Test
    fun reducedMotionTapOnlyChangesTheEyesAndTheHopSettles() {
        for (pose in listOf(Pose.ALERT, Pose.WAITING, Pose.CONTENT)) {
            draw(pose, 0.18f)
            val still = pixels.copyOf()
            draw(pose, 0.18f, blinkOnly = true)
            assertFalse(still.contentEquals(pixels))
            for (i in pixels.indices) {
                if (still[i] != pixels[i]) assertTrue(i % bitmap.width - 8 in 80..137 && i / bitmap.width - 8 in 38..75)
            }
            draw(pose, 0.18f, CheckCatArt.BLINK + 1)
            assertArrayEquals(still, pixels)
        }
    }
}
