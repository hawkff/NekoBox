package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import xyz.nekobyte.nekobox.bg.BaseService.State
import kotlin.math.abs

/** Only actual vertical travel can hide the orb. A short reversal or a pause between fling frames shouldn't flash it. */
internal class OrbScroll(context: Context) : AccessibilityManager.TouchExplorationStateChangeListener {
    private val accessibility = requireNotNull(context.getSystemService(AccessibilityManager::class.java))
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val main = Handler(Looper.getMainLooper())
    private val settled = Runnable { reset() }
    private var distance = 0f
    var hidden by mutableStateOf(false)
        private set

    init {
        accessibility.addTouchExplorationStateChangeListener(this)
    }

    override fun onTouchExplorationStateChanged(enabled: Boolean) {
        if (enabled) reset()
    }

    fun dispose() {
        accessibility.removeTouchExplorationStateChangeListener(this)
        reset()
    }

    fun reset() {
        main.removeCallbacks(settled)
        distance = 0f
        hidden = false
    }

    fun onScroll(dy: Float, state: State, applying: Boolean) {
        val steady = state == State.Stopped || state == State.Connected
        if (!steady || applying || accessibility.isTouchExplorationEnabled) return reset()
        if (dy == 0f) return
        // Down the page takes two slops, back toward the top only one. Ignore tiny changes in the other direction.
        distance = if ((dy < 0f && !hidden) || (dy > 0f && hidden)) distance + abs(dy) else 0f
        val threshold = if (hidden) slop else 2 * slop
        if (distance >= threshold) {
            hidden = !hidden
            distance = 0f
        }
        main.removeCallbacks(settled)
        if (hidden || distance > 0f) main.postDelayed(settled, 350L)
    }
}
