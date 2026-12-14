package xyz.nekobyte.nekobox.widget

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OrbLightTest {
    private fun at(ms: Int) = ms.toFloat() / OrbRing.QUASAR

    @Test
    fun glowAppearsImmediatelyAndCrestsWithTheJets() {
        assertEquals(0f, OrbLight.strength(-1f), 0f)
        assertEquals(0f, OrbLight.strength(0f), 0f)
        assertTrue(OrbLight.strength(at(50)) > 0.15f)
        assertTrue(OrbLight.reach(at(100)) in 0f..0.25f)
        assertEquals(0.5f, OrbLight.reach(at(280)), 0.001f)
        assertEquals(-1f, OrbRing.jetProgress(at(559)), 0f)
        assertEquals(0f, OrbRing.jetProgress(at(560)), 0.001f)
        for (ms in 560..644 step 14) {
            assertEquals(1f, OrbLight.strength(at(ms)), 0.001f)
            assertEquals(1f, OrbLight.reach(at(ms)), 0.001f)
        }
        assertEquals(0.1f, OrbRing.jetProgress(at(644)), 0.001f)
        assertEquals(1f, OrbRing.jetProgress(1f), 0.001f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bothFrontsReachTheWholePerimeterWithoutWashingOutTheCenter() {
        val window = FrameLayout(RuntimeEnvironment.getApplication())
        val button = OrbView(window.context)
        val light = OrbLight(window.context)
        window.addView(button)
        for ((w, h) in listOf(360 to 800, 800 to 360)) {
            window.layout(0, 0, w, h)
            button.layout(w / 2 - 36, h - 104, w / 2 + 36, h - 32)
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            fun alpha(x: Int, y: Int) = Color.alpha(bitmap.getPixel(x, y))
            light.show(button, BlackHole.BLUE_MID, at(280))
            light.draw(canvas)
            assertEquals(0, alpha(w / 2, 1))
            bitmap.eraseColor(Color.TRANSPARENT)
            light.show(button, BlackHole.BLUE_MID, at(560))
            light.draw(canvas)
            for (x in 0 until w) assertTrue("horizontal gap at $x", alpha(x, 1) > 60 && alpha(x, h - 2) > 60)
            for (y in 0 until h) assertTrue("vertical gap at $y", alpha(1, y) > 60 && alpha(w - 2, y) > 60)
            assertEquals(0, alpha(w / 2, h / 2))
        }
        light.clear()
    }

    @Test
    fun lightRecedesWithoutASecondFlashOrAVisibleCut() {
        for (ms in 1..1400) {
            val t = at(ms)
            val previous = at(ms - 1)
            val direction = if (ms <= 560) 1 else -1
            assertTrue(OrbLight.strength(t) in 0f..1f)
            assertTrue((OrbLight.strength(t) - OrbLight.strength(previous)) * direction >= -0.00001f)
            assertTrue((OrbLight.reach(t) - OrbLight.reach(previous)) * direction >= -0.00001f)
        }
        assertTrue(OrbLight.strength(at(1200)) < 0.08f)
        assertEquals(0f, OrbLight.strength(1f), 0f)
    }
}
