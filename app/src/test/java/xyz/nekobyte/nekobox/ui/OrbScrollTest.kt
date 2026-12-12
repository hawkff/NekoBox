package xyz.nekobyte.nekobox.ui

import android.os.Looper
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.BaseService.State
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class OrbScrollTest {
    private val context = RuntimeEnvironment.getApplication()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val scroll = OrbScroll(context)

    @After
    fun dispose() = scroll.dispose()

    @Test
    fun smallStepsAddUpAndTheOrbReturnsOnReversalOrAfterTheFling() {
        scroll.onScroll(-slop, State.Stopped, false)
        assertFalse(scroll.hidden)
        scroll.onScroll(-slop, State.Stopped, false)
        assertTrue(scroll.hidden)
        scroll.onScroll(slop / 2, State.Stopped, false)
        assertTrue(scroll.hidden)
        scroll.onScroll(slop / 2, State.Stopped, false)
        assertFalse(scroll.hidden)
        scroll.onScroll(-3 * slop, State.Connected, false)
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(250))
        scroll.onScroll(-slop, State.Connected, false)
        main.idleFor(Duration.ofMillis(250))
        assertTrue(scroll.hidden)
        main.idleFor(Duration.ofMillis(150))
        assertFalse(scroll.hidden)
    }

    @Test
    fun serviceTransitionsApplyAndTouchExplorationKeepTheButtonInReach() {
        for (state in listOf(State.Idle, State.Connecting, State.Stopping)) {
            scroll.onScroll(-3 * slop, state, false)
            assertFalse(scroll.hidden)
        }
        scroll.onScroll(-3 * slop, State.Connected, true)
        assertFalse(scroll.hidden)
        scroll.onScroll(-3 * slop, State.Connected, false)
        assertTrue(scroll.hidden)
        val manager = shadowOf(requireNotNull(context.getSystemService(AccessibilityManager::class.java)))
        manager.setTouchExplorationEnabled(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(scroll.hidden)
        scroll.onScroll(-3 * slop, State.Connected, false)
        assertFalse(scroll.hidden)
        manager.setTouchExplorationEnabled(false)
    }
}
