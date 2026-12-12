package xyz.nekobyte.nekobox.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroupOverlay
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import kotlin.math.min

/** A wave from the orb along the window's edges. The overlay paints only the narrow bands, never a layer of the screen. */
internal class OrbLight(context: Context) : View(context) {
    private val band = 34f * resources.displayMetrics.density
    private val light = Paint()
    private var host: ViewGroupOverlay? = null
    private var pulse: ValueAnimator? = null
    private var reach = 0f
    private var strength = 0f

    fun start(window: ViewGroup, color: Int) {
        clear()
        light.shader = RadialGradient(0f, 0f, 1f, color, ColorUtils.setAlphaComponent(color, 0), Shader.TileMode.CLAMP)
        layout(0, 0, window.width, window.height)
        host = window.overlay.also { it.add(this) }
        play(connected = false)
    }

    fun connected() {
        if (host != null) play(connected = true)
    }

    fun clear() {
        pulse?.cancel()
        pulse = null
        host?.remove(this)
        host = null
        reach = 0f
        strength = 0f
    }

    // Even a connection that comes up in one frame sends a whole wave. A slow one holds a dim light at the margins.
    private fun play(connected: Boolean) {
        pulse?.cancel()
        val from = reach
        val level = strength
        pulse = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (connected) 850L else 1200L
            addUpdateListener {
                val t = it.animatedFraction
                if (connected) {
                    val rise = min(1f, t / 0.28f)
                    reach = from + (1f - from) * rise
                    strength = (level + (1f - level) * rise) * min(1f, (1f - t) / 0.65f)
                    if (t >= 1f) {
                        host?.remove(this@OrbLight)
                        host = null
                    }
                } else {
                    reach = 0.9f * t
                    strength = min(1f, t * 4f) * (0.85f - 0.35f * t)
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        // The glow travels inward as it climbs, reaching its full depth for the connection flash.
        val depth = band * (0.25f + 0.75f * reach)
        light.alpha = (strength * 164).toInt()
        // A soft ellipse at the foot spreads to the corners, then the two sides travel up to meet at the crown.
        canvas.withTranslation(w / 2f, h) {
            withScale(w * (0.1f + 0.8f * reach), depth) { drawRect(-1f, -1f, 1f, 0f, light) }
        }
        val up = ((reach - 0.2f) / 0.8f).coerceIn(0f, 1f)
        if (up == 0f) return
        light.alpha = (light.alpha * min(1f, up * 4f)).toInt()
        for (side in 0..1) {
            canvas.withTranslation(side * w, h * (1f - 0.64f * up)) {
                withScale(depth, h * (0.18f + 0.63f * up)) { drawRect(-1f, -1f, 1f, 1f, light) }
            }
        }
        if (up > 0.7f) {
            light.alpha = (light.alpha * (up - 0.7f) * 2.5f).toInt()
            for (side in 0..1) {
                canvas.withTranslation(side * w, 0f) {
                    withScale(w * up * 0.8f, depth) { drawRect(-1f, 0f, 1f, 1f, light) }
                }
            }
        }
    }
}
