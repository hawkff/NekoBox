package xyz.nekobyte.nekobox.widget

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
