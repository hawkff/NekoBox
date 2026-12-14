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

/** Diffuse light spreads from the button as the disk collapses. Only the jets wait for ignition. */
internal class OrbLight(context: Context) : View(context) {
    private lateinit var orb: OrbView
    private val origin = IntArray(2)
    private var progress = -1f
    private val dp = resources.displayMetrics.density
    private val light = Paint(Paint.DITHER_FLAG)
    private val band = Paint(Paint.DITHER_FLAG)
    private var peak = 0f
    private var host: ViewGroupOverlay? = null
    private var ringColor = Color.TRANSPARENT
    private val beam = Paint(Paint.ANTI_ALIAS_FLAG)
    private val jet = Path().apply {
        moveTo(-0.5f, 0f)
        quadTo(-0.08f, -0.5f, 0f, -1f)
        quadTo(0.08f, -0.5f, 0.5f, 0f)
        close()
    }

    fun show(orb: OrbView, color: Int, progress: Float) {
        val window = orb.rootView as? ViewGroup ?: return
        if (host == null || width != window.width || height != window.height) {
            layout(0, 0, window.width, window.height)
        }
        if (ringColor != color) {
            ringColor = color
            peak = if (color == BlackHole.BLUE_MID) 123f else 82f
            val clear = ColorUtils.setAlphaComponent(color, 0)
            val colors = intArrayOf(color, ColorUtils.setAlphaComponent(color, 139), ColorUtils.setAlphaComponent(color, 34), clear)
            val stops = floatArrayOf(0f, 0.24f, 0.62f, 1f)
            light.shader = RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP)
            band.shader = LinearGradient(0f, 0f, 0f, 1f, colors, stops, Shader.TileMode.MIRROR)
            beam.shader = LinearGradient(0f, 0f, 0f, -1f, intArrayOf(Color.WHITE, color, clear), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
        }
        if (host == null) {
            this.orb = orb
            host = window.overlay.also { it.add(this) }
        }
        this.progress = progress
        invalidate()
    }

    fun clear() {
        host?.remove(this)
        host = null
    }

    // Both poles clear the button's rim almost at once. The wider sheath fades with the bright spine.
    private fun drawJets(canvas: Canvas, radius: Float, burst: Float) {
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

    // In edge coordinates, x follows the perimeter and y is distance into the screen.
    // The soft leading cap crosses each corner before the solid part of the wave.
    private fun Canvas.edge(length: Float, front: Float, depth: Float, feather: Float) {
        if (front <= -feather) return
        if (front > 0f) {
            withScale(1f, depth) { drawRect(0f, -1f, min(front, length), 1f, band) }
        }
        if (front < length) {
            withTranslation(front, 0f) {
                withScale(feather, depth) {
                    drawRect(maxOf(0f, -front / feather), -1f, min(1f, (length - front) / feather), 1f, light)
                }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (progress <= 0f || progress >= 1f) return
        orb.getLocationInWindow(origin)
        val radius = orb.width / 2f
        val cx = origin[0] + radius
        val cy = origin[1] + orb.height / 2f
        val front = reach(progress)
        val intensity = strength(progress) * peak
        val h = height.toFloat()
        val depth = min(54f * dp, min(width, height) * 0.18f) * (0.32f + 0.68f * front)
        val feather = 2.8f * depth
        val rim = min(cy + radius, h)
        band.alpha = intensity.toInt()
        light.alpha = band.alpha
        canvas.withTranslation(cx, 0f) {
            for (right in 0..1) {
                val half = if (right == 0) cx else width - cx
                if (half <= 0f) continue
                val distance = (2 * half + h) * front
                val floor = rim + (h - rim) * smooth(distance / half)
                withScale(if (right == 0) -1f else 1f, 1f) {
                    withTranslation(0f, floor) { edge(half, distance, depth, feather) }
                    withTranslation(half, h) {
                        rotate(-90f)
                        edge(h, distance - half, depth, feather)
                    }
                    withTranslation(half, 0f) {
                        rotate(180f)
                        edge(half, distance - half - h, depth, feather)
                    }
                }
            }
        }
        val burst = OrbRing.jetProgress(progress)
        if (burst > 0f && radius > 0f) canvas.withTranslation(cx, cy) { drawJets(this, radius, burst) }
    }

    internal companion object {
        // Once the two fronts meet, let the whole perimeter fade in place.
        private const val CREST = OrbRing.IGNITION + (1f - OrbRing.IGNITION) * 0.1f
        private const val ONSET = 90f / OrbRing.QUASAR
        private fun smooth(value: Float): Float {
            val t = value.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        fun reach(progress: Float) = smooth(progress / OrbRing.IGNITION)

        fun strength(progress: Float): Float {
            if (progress <= 0f || progress >= 1f) return 0f
            if (progress < OrbRing.IGNITION) {
                val t = progress / OrbRing.IGNITION
                return min(1f, progress / ONSET) * (0.35f + 0.65f * t * t)
            }
            val remaining = ((1f - progress) / (1f - CREST)).coerceAtMost(1f)
            return remaining * remaining
        }
    }
}
