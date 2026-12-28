package xyz.nekobyte.nekobox.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.HapticFeedbackConstantsCompat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.nekobyte.nekobox.bg.BaseService.State

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class OrbRingTest {
    private val orb = OrbRing(View(RuntimeEnvironment.getApplication())).apply { offColor = Color.GRAY }

    // Hue, ring, rim, twinkle, turns a second.
    private fun shows(vararg levels: Float) = assertArrayEquals(levels, orb.levels, 0.001f)

    @Test
    fun eachStateShowsAtOnceWhenTheChangeIsNotAnimated() {
        orb.show(State.Connecting, animate = false)
        shows(1f, 0.35f, 0f, 0f, 1f)
        orb.show(State.Connected, animate = false)
        shows(1f, 1f, 1f, 1f, 0.15f)
        // Opening on a connection shows it connected, without the burst of connecting.
        assertEquals(-1f, orb.burst, 0f)
        orb.show(State.Stopping, animate = false)
        shows(0f, 0f, 0f, 0f, 0f)
        orb.show(State.Connected, animate = false)
        orb.show(State.Stopped, animate = false)
        shows(0f, 0f, 0f, 0f, 0f)
    }

    @Test
    fun aHiddenOrbLandsAChangeUnderWay_andShowsLaterOnesAtOnce() {
        orb.show(State.Connecting, animate = true)
        orb.pause()
        shows(1f, 0.35f, 0f, 0f, 1f)
        orb.show(State.Connected, animate = true)
        shows(1f, 1f, 1f, 1f, 0.15f)
        // No burst plays where nobody sees it.
        assertEquals(-1f, orb.burst, 0f)
    }

    @Test
    fun theLightStartsWithSuccessAndTheJetsWaitForInversion() {
        var screen = -1f
        val ring = OrbRing(View(RuntimeEnvironment.getApplication())) { screen = it }
        ring.show(State.Connecting, animate = true)
        assertEquals(-1f, screen, 0f)
        ring.show(State.Connected, animate = true)
        assertEquals(0f, screen, 0.001f)
        val canvas = Canvas(Bitmap.createBitmap(216, 216, Bitmap.Config.ARGB_8888))
        for (frame in listOf(0.2f, 0.39f, 0.4f, 0.55f, 0.85f)) {
            ring.quasarFrame(frame)
            ring.draw(canvas, 108f, 108f, 108f)
            assertEquals(frame, screen, 0f)
            if (frame < 0.4f) {
                assertTrue(ring.inversion > 0f)
                assertEquals(-1f, ring.burst, 0f)
            } else {
                assertTrue(ring.burst >= 0f)
            }
            if (frame == 0.4f) assertEquals(1f, ring.inversion, 0f)
        }
        assertEquals(0f, ring.inversion, 0f)
        ring.show(State.Stopping, animate = true)
        assertEquals(-1f, screen, 0f)
    }

    @Test
    fun theCometDoesNotBlinkOutOnTheFirstFrameOfSuccess() {
        orb.show(State.Connecting, animate = false)
        assertEquals(1f, orb.trailAlpha, 0f)
        orb.show(State.Connected, animate = true)
        assertEquals(1f, orb.trailAlpha, 0f)
        orb.quasarFrame(OrbRing.IGNITION / 2)
        assertEquals(0.5f, orb.trailAlpha, 0.001f)
        orb.quasarFrame(OrbRing.IGNITION)
        assertEquals(0f, orb.trailAlpha, 0f)
        orb.pause()
    }

    @Test
    fun theJetsFollowAWindowResizeDuringTheSameBurst() {
        val window = FrameLayout(RuntimeEnvironment.getApplication())
        val button = OrbView(window.context)
        val light = OrbLight(window.context)
        window.addView(button)
        window.layout(0, 0, 360, 800)
        light.show(button, Color.BLUE, 0.1f)
        assertEquals(360, light.width)
        assertEquals(800, light.height)
        window.layout(0, 0, 800, 360)
        light.show(button, Color.BLUE, 0.3f)
        assertEquals(800, light.width)
        assertEquals(360, light.height)
        light.clear()
    }

    @Test
    fun leavingDuringInversionCancelsTheBurst() {
        orb.show(State.Connecting, animate = true)
        orb.show(State.Connected, animate = true)
        orb.quasarFrame(0.3f)
        orb.pause()
        assertEquals(0f, orb.inversion, 0f)
        assertEquals(-1f, orb.burst, 0f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theConnectedRimKeepsItsContrastAtMdpi() {
        val bitmap = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888)
        orb.still(State.Connected)
        orb.draw(Canvas(bitmap), 36f, 36f, 36f)
        // At the cardinal points a whole pixel fits inside the rim, apart from antialiasing.
        assertTrue(Color.alpha(bitmap.getPixel(36, 0)) > 170)
    }

    @Test
    fun theWidgetKeepsItsStillRingInEveryState() {
        // A widget can draw off the main thread: no animator may start here.
        for (state in State.entries) {
            orb.still(state)
            when (state) {
                State.Connecting -> shows(1f, 0.35f, 0f, 0f, 1f)
                State.Connected -> shows(1f, 1f, 1f, 1f, 0.15f)
                State.Stopping -> shows(0.5f, 0.15f, 0f, 0f, 0f)
                else -> shows(0f, 0f, 0f, 0f, 0f)
            }
            assertEquals(0f, orb.trailAlpha, 0f)
            assertEquals(-1f, orb.burst, 0f)
        }
    }

    @Test
    fun feedbackDistinguishesARealFailureFromStoppingOrBinding() {
        val feedback = ConnectionFeedback()
        assertEquals(HapticFeedbackConstantsCompat.CLOCK_TICK, feedback.onState(State.Stopped, State.Connecting))
        assertEquals(HapticFeedbackConstantsCompat.CONFIRM, feedback.onState(State.Connecting, State.Connected))
        assertEquals(HapticFeedbackConstantsCompat.REJECT, feedback.onState(State.Stopping, State.Stopped, "failed"))
        assertEquals(HapticFeedbackConstantsCompat.REJECT, feedback.onState(State.Stopping, State.Connecting, "blocked"))
        assertNull(feedback.onState(State.Connecting, State.Connecting))
        assertNull(feedback.onState(State.Stopping, State.Stopped))
        assertNull(feedback.onState(State.Idle, State.Connected))
    }

    @Test
    fun consecutiveReportsOfTheSameFailureRejectOnlyOnce() {
        val feedback = ConnectionFeedback()
        val reject = HapticFeedbackConstantsCompat.REJECT
        assertEquals(reject, feedback.onState(State.Stopping, State.Stopped, "failed"))
        assertNull(feedback.onState(State.Stopped, State.Stopped, "failed"))
        assertEquals(reject, feedback.onState(State.Stopped, State.Stopped, "different"))
        assertNull(feedback.onState(State.Stopped, State.Stopped))
        assertEquals(reject, feedback.onState(State.Stopped, State.Stopped, "different"))
    }

    @Test
    fun everyStateDraws_onDarkAndLightThemes() {
        val canvas = Canvas(Bitmap.createBitmap(216, 216, Bitmap.Config.ARGB_8888))
        for (dark in listOf(true, false)) {
            // A fresh orb a theme: the black hole makes its textures and shaders for the theme it first draws on.
            val orb = OrbRing(View(RuntimeEnvironment.getApplication())).apply {
                offColor = Color.GRAY
                this.dark = dark
            }
            for (state in listOf(State.Idle, State.Connecting, State.Connected, State.Stopping, State.Stopped)) {
                orb.show(state, animate = false)
                orb.draw(canvas, 108f, 108f, 108f)
            }
        }
    }
}
