package xyz.nekobyte.nekobox.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroupOverlay
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withRotation
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import kotlin.math.min
import kotlin.math.pow

/** A wave along the window edges and a burst around the orb, drawn above the button's clip. */
internal class OrbLight(context: Context) : View(context) {
    private lateinit var orb: OrbView
    private val origin = IntArray(2)
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private var burst = 0f
    private val band = 46f * resources.displayMetrics.density
    private val beam = Paint(Paint.ANTI_ALIAS_FLAG)
    private val jet = Path().apply {
        moveTo(-0.5f, 0f)
        quadTo(-0.08f, -0.5f, 0f, -1f)
        quadTo(0.08f, -0.5f, 0.5f, 0f)
        close()
    }
    private val light = Paint()
    private var host: ViewGroupOverlay? = null

    fun show(orb: OrbView, color: Int, progress: Float) {
        val window = orb.rootView as? ViewGroup ?: return
        if (width != window.width || height != window.height) layout(0, 0, window.width, window.height)
        if (host == null) {
            this.orb = orb
            arc.color = color
            val clear = ColorUtils.setAlphaComponent(color, 0)
            light.shader = RadialGradient(0f, 0f, 1f, color, clear, Shader.TileMode.CLAMP)
            beam.shader = LinearGradient(0f, 0f, 0f, -1f, intArrayOf(Color.WHITE, color, clear), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
            host = window.overlay.also { it.add(this) }
        }
        burst = progress
        invalidate()
    }

    fun clear() {
        host?.remove(this)
        host = null
    }

    // Both poles clear the button's rim almost at once. The wider sheath fades with the bright spine.
    private fun drawJets(canvas: Canvas, radius: Float) {
        val fade = ((0.85f - burst) / 0.55f).coerceIn(0f, 1f)
        if (fade == 0f) return
        val length = min(radius * 5.5f, height * 0.32f) * (1f - (1f - min(1f, burst / 0.26f)).pow(3))
        canvas.withRotation(BlackHole.TILT) {
            repeat(2) {
                beam.alpha = (fade * 96).toInt()
                withScale(radius * 0.47f, length) { drawPath(jet, beam) }
                beam.alpha = (fade * 255).toInt()
                withScale(radius * 0.12f, length) { drawPath(jet, beam) }
                rotate(180f)
            }
        }
    }

    // The disk breaks past the rim on success. Follow the button as the stats bar lifts it.
    private fun drawBurst(canvas: Canvas) {
        orb.getLocationInWindow(origin)
        val radius = orb.width / 2f
        val out = 1f - (1f - burst) * (1f - burst)
        val fade = (1f - burst) * min(1f, burst * 12f)
        canvas.withTranslation(origin[0] + radius, origin[1] + orb.height / 2f) {
            drawJets(this, radius)
            val front = radius + width.coerceAtMost(height) * 0.62f * out
            arc.strokeWidth = radius * 0.035f
            arc.alpha = (fade * 160).toInt()
            drawCircle(0f, 0f, front, arc)
            withRotation(BlackHole.TILT + 110f * out) {
                for (i in 0 until 12) {
                    val r = radius * (1f + (1f + i % 3 * 0.45f) * out)
                    val sweep = (18f + i % 4 * 7f) * (1f - burst)
                    arc.strokeWidth = radius * 0.13f
                    arc.alpha = (fade * 66).toInt()
                    drawArc(-r, -r, r, r, i * 30f, sweep, false, arc)
                    arc.strokeWidth = radius * 0.045f
                    arc.alpha = (fade * 255).toInt()
                    drawArc(-r, -r, r, r, i * 30f, sweep, false, arc)
                }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (burst <= 0f) return
        drawBurst(canvas)
        val reach = min(1f, burst / 0.32f)
        val strength = min(1f, burst * 12f) * min(1f, (1f - burst) / 0.68f)
        val w = width.toFloat()
        val h = height.toFloat()
        // The glow travels inward as it climbs, reaching its full depth for the connection flash.
        val depth = band * (0.25f + 0.75f * reach)
        light.alpha = (strength * 200).toInt()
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
