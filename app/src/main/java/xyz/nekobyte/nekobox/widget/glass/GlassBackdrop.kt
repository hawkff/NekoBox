package xyz.nekobyte.nekobox.widget.glass

import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderNode
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.RequiresApi

/**
 * The content of a View screen behind glass. While liquid glass is on (Android 13), the container records its
 * children into a render node, which MainShell's frost draws again. No screen is a View any more; MainShell's
 * View-screen path (R.id.glass_content) still names it.
 */
class GlassBackdrop(val view: ViewGroup) {
    private val recorder = if (Build.VERSION.SDK_INT >= 33) Recorder() else null

    /** The children as drawn in the last frame; null until the container has drawn with glass on. */
    @get:RequiresApi(33)
    val node: RenderNode? get() = recorder?.node?.takeIf { it.hasDisplayList() }

    fun dispatchDraw(canvas: Canvas, drawChildren: (Canvas) -> Unit) {
        val recorder = recorder
        if (Build.VERSION.SDK_INT < 33 || recorder == null || !Glass.enabled || !canvas.isHardwareAccelerated || view.width == 0 || view.height == 0) {
            drawChildren(canvas)
        } else {
            recorder.draw(canvas, view, drawChildren)
        }
    }

    @RequiresApi(33)
    private class Recorder {
        val node = RenderNode("glass backdrop")

        fun draw(canvas: Canvas, view: View, drawChildren: (Canvas) -> Unit) {
            node.setPosition(0, 0, view.width, view.height)
            drawChildren(node.beginRecording(view.width, view.height))
            node.endRecording()
            canvas.drawRenderNode(node)
        }
    }
}

class GlassBackdropFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {
    val backdrop = GlassBackdrop(this)

    override fun dispatchDraw(canvas: Canvas) = backdrop.dispatchDraw(canvas) { super.dispatchDraw(it) }
}
