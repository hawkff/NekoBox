package xyz.nekobyte.nekobox.widget

import android.content.Context
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat
import xyz.nekobyte.nekobox.bg.BaseService.State
import xyz.nekobyte.nekobox.ktx.AnimationScaleObserver
import xyz.nekobyte.nekobox.ktx.animationsOn
import xyz.nekobyte.nekobox.ktx.getColorAttr

/**
 * The connect button's orb, a black hole inside a ring of marks ([OrbRing]), which shows the connection's state. The
 * button around it is the shell's (BottomRoom); this view draws and gives feedback on live changes.
 */
class OrbView(context: Context) : View(context) {
    private val orb = OrbRing(this).apply {
        offColor = context.getColorAttr(android.R.attr.textColorSecondary)
        dark = ColorUtils.calculateLuminance(context.getColorAttr(android.R.attr.textColorPrimary)) > 0.5
    }

    private var light: OrbLight? = null
    private var motion = context.animationsOn()
    private val animationScale = AnimationScaleObserver(context) {
        motion = it
        updateMotion()
    }

    /** Whether the button shows: the orb moves only then, in a window on screen. */
    var showing = true
        set(value) {
            if (field == value) return
            field = value
            updateMotion()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // A layer of its own: the glass pane around it is drawn again whenever the content under it moves, and should
        // not draw the ring's marks again each time.
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    private val visible get() = showing && isShown && windowVisibility == VISIBLE

    fun reject() {
        if (visible) ViewCompat.performHapticFeedback(this, HapticFeedbackConstantsCompat.REJECT)
    }

    fun show(state: State, animate: Boolean, failed: Boolean = false) {
        val previous = orb.state
        if (animate && previous == state && !failed) return
        val live = animate && visible
        orb.show(state, live && motion)
        if (live) connectionFeedback(previous, state, failed)?.let { ViewCompat.performHapticFeedback(this, it) }
        when {
            !live || !motion || failed -> light?.clear()

            state == State.Connecting -> {
                val window = rootView as? ViewGroup ?: return
                val wave = light ?: OrbLight(context).also { light = it }
                wave.start(window, orb.ringColor)
            }

            state == State.Connected -> light?.connected()

            else -> light?.clear()
        }
    }

    override fun onDraw(canvas: Canvas) = orb.draw(canvas, width / 2f, height / 2f, minOf(width, height) / 2f)

    // The orb moves only while the button is on screen: other screens and a scrolling list hide it, and the app in
    // the background hides its window.
    private fun updateMotion() {
        if (motion && isAttachedToWindow && windowVisibility == VISIBLE && showing) {
            orb.resume()
        } else {
            orb.pause()
            light?.clear()
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animationScale.attach()
        motion = context.animationsOn()
        updateMotion()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateMotion()
    }

    override fun onDetachedFromWindow() {
        animationScale.detach()
        light?.clear()
        orb.pause()
        super.onDetachedFromWindow()
    }
}

// A normal stop and a failed start both pass through Stopping. Only the service's reported error is a rejection.
internal fun connectionFeedback(previous: State, state: State, failed: Boolean): Int? = when {
    failed -> HapticFeedbackConstantsCompat.REJECT
    previous == state -> null
    state == State.Connecting -> HapticFeedbackConstantsCompat.CLOCK_TICK
    state == State.Connected && previous == State.Connecting -> HapticFeedbackConstantsCompat.CONFIRM
    else -> null
}
