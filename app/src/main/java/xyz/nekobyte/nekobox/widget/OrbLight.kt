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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.min
import kotlin.math.pow

/** Diffuse light spreads from the button as the disk collapses. Only the jets wait for ignition. */
internal class OrbLight(context: Context) : View(context) {
    private lateinit var orb: OrbView
    private val origin = IntArray(2)
    private var progress = -1f
    private val dp = resources.displayMetrics.density
    private val light = Paint(Paint.DITHER_FLAG)
    private var peak = 0f
    private var floorY = 0f
    private var topInset = 0f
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
            val insets = ViewCompat.getRootWindowInsets(window)
            topInset = (insets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0).toFloat()
            floorY = (height - (insets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0)).toFloat()
        }
        if (ringColor != color) {
            ringColor = color
            peak = if (color == BlackHole.BLUE_MID) 158f else 102f
            val clear = ColorUtils.setAlphaComponent(color, 0)
            light.shader = RadialGradient(0f, 0f, 1f, color, clear, Shader.TileMode.CLAMP)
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

    override fun onDraw(canvas: Canvas) {
        if (progress <= 0f || progress >= 1f) return
        orb.getLocationInWindow(origin)
        val radius = orb.width / 2f
        val cx = origin[0] + radius
        val cy = origin[1] + orb.height / 2f
        val front = reach(progress)
        val intensity = strength(progress) * peak
        val swell = smooth((progress - OrbRing.IGNITION) / (CREST - OrbRing.IGNITION))
        val depth = dp * (46f + 6f * swell) * (0.25f + 0.75f * front)

        // First spill under the button, then around the corners. The moving center follows the stats bar.
        light.alpha = intensity.toInt()
        val spill = smooth(front / 0.4f)
        val rim = min(cy + radius, floorY)
        canvas.withTranslation(cx, rim + (floorY - rim) * spill) {
            val spread = width * (0.12f + 0.6f * spill)
            withScale(spread, depth) { drawRect(-1f, -1f, 1f, 1f, light) }
        }
        val rise = smooth((front - 0.25f) / 0.3f)
        if (rise > 0f) {
            light.alpha = (intensity * rise).toInt()
            val center = floorY + (cy - floorY) * front
            val span = depth + 0.78f * (cy - topInset).coerceAtLeast(0f) * front
            for (side in 0..1) {
                canvas.withTranslation(side * width.toFloat(), center) {
                    withScale(depth, span) { drawRect(-1f, -1f, 1f, 1f, light) }
                }
            }
        }
        val burst = OrbRing.jetProgress(progress)
        if (burst > 0f && radius > 0f) canvas.withTranslation(cx, cy) { drawJets(this, radius, burst) }
    }

    internal companion object {
        // Hold the peak through the first tenth of the jet, then let the top of the glow recede first.
        private const val CREST = OrbRing.IGNITION + (1f - OrbRing.IGNITION) * 0.1f
        private const val ONSET = 90f / OrbRing.QUASAR
        private fun smooth(value: Float): Float {
            val t = value.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        fun reach(progress: Float) = if (progress < OrbRing.IGNITION) {
            smooth(progress / OrbRing.IGNITION)
        } else {
            1f - 0.8f * smooth((progress - CREST) / (1f - CREST))
        }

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
