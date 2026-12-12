package xyz.nekobyte.nekobox.widget

import android.content.Context
import android.graphics.Canvas
import android.view.View
import androidx.core.graphics.ColorUtils
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.ktx.getColorAttr

/**
 * The connect button's orb, a black hole inside a ring of marks ([OrbRing]), which shows the connection's state. The
 * button around it is the shell's (BottomRoom); this view only draws.
 */
class OrbView(context: Context) : View(context) {
    private val orb = OrbRing(this).apply {
        offColor = context.getColorAttr(android.R.attr.textColorSecondary)
        dark = ColorUtils.calculateLuminance(context.getColorAttr(android.R.attr.textColorPrimary)) > 0.5
    }

    /** Whether the button shows: the orb moves only then, in a window on screen. */
    var showing = true
        set(value) {
            field = value
            updateMotion()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // A layer of its own: the glass pane around it is drawn again whenever the content under it moves, and should
        // not draw the ring's marks again each time.
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun show(state: BaseService.State, animate: Boolean) = orb.show(state, animate)

    override fun onDraw(canvas: Canvas) = orb.draw(canvas, width / 2f, height / 2f, minOf(width, height) / 2f)

    // The orb moves only while the button is on screen: other screens and a scrolling list hide it, and the app in
    // the background hides its window.
    private fun updateMotion() {
        if (isAttachedToWindow && windowVisibility == VISIBLE && showing) orb.resume() else orb.pause()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateMotion()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateMotion()
    }

    override fun onDetachedFromWindow() {
        orb.pause()
        super.onDetachedFromWindow()
    }
}
