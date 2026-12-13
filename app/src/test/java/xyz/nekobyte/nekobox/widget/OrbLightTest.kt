package xyz.nekobyte.nekobox.widget

import android.app.Application
import android.graphics.RectF
import android.view.View
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class OrbLightTest {
    @Test
    fun theHeadsGatherSpeedThenStopTogetherWhileTheTailsCatchUp() {
        assertEquals(0f, OrbLight.travel(-1f), 0f)
        assertEquals(0f, OrbLight.travel(0f), 0f)
        for (frame in 1..80) {
            assertTrue(OrbLight.travel(frame / 100f) > OrbLight.travel((frame - 1) / 100f))
        }
        val cruise = OrbLight.travel(0.4f) - OrbLight.travel(0.3f)
        assertTrue(cruise > OrbLight.travel(0.1f))
        assertTrue(cruise > 1f - OrbLight.travel(0.7f))
        assertEquals(1f, OrbLight.travel(0.8f), 0.0001f)
        assertEquals(OrbLight.travel(0.8f), OrbLight.travel(1f), 0f)
    }

    @Test
    fun eachTrailFollowsTheRimRoundsBothCornersAndMeetsAtWindowCenter() {
        val window = View(RuntimeEnvironment.getApplication())
        for (side in floatArrayOf(-1f, 1f)) {
            val orbit = OrbLight.Orbit(side)
            for (landscape in listOf(false, true)) {
                window.layout(0, 0, if (landscape) 800 else 360, if (landscape) 360 else 800)
                val bounds = if (landscape) RectF(32f, 28f, 748f, 356f) else RectF(4f, 28f, 356f, 772f)
                orbit.fit(window, bounds, 1f)
                val center = window.width / 2f
                val edge = if (side < 0f) bounds.left else bounds.right
                val point = FloatArray(2)
                fun at(distance: Float, x: Float, y: Float) {
                    assertTrue(orbit.measure.getPosTan(distance, point, null))
                    assertArrayEquals(floatArrayOf(x, y), point, 0.5f)
                }
                for (cy in floatArrayOf(bounds.bottom - 52f, bounds.bottom - 104f)) {
                    orbit.trace(center, cy, 36f)
                    at(0f, center + side * 21.6f, cy + 28.8f)
                    val end = orbit.measure.length
                    at(end, center, bounds.top)
                    val corner = 24f
                    val arc = corner * PI.toFloat() / 2f
                    val inset = corner * (1f - sqrt(0.5f))
                    val upper = end - (abs(center - edge) - corner) - arc / 2f
                    val lower = upper - arc - (bounds.height() - 2f * corner)
                    at(upper, edge - side * inset, bounds.top + inset)
                    at((upper + lower) / 2f, edge, bounds.centerY())
                    at(lower, edge - side * inset, bounds.bottom - inset)
                }
            }
        }
    }
}
