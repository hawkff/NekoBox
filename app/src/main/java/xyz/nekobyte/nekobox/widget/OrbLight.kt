package xyz.nekobyte.nekobox.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroupOverlay
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withRotation
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/** Two trails leave the orb's rim with the jets and meet above the window's content. */
internal class OrbLight(context: Context) : View(context) {
    private lateinit var orb: OrbView
    private val origin = IntArray(2)
    private var burst = 0f
    private val dp = resources.displayMetrics.density
    private val edges = RectF()
    private val left = Orbit(-1f)
    private val right = Orbit(1f)
    private val position = FloatArray(2)
    private val tangent = FloatArray(2)
    private val mesh = FloatArray((STEPS + 1) * 4)
    private val trail = Paint(Paint.FILTER_BITMAP_FLAG)
    private lateinit var ribbon: Bitmap
    private var ringColor = Color.TRANSPARENT
    private val tip = Paint(Paint.ANTI_ALIAS_FLAG)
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
        if (host == null || width != window.width || height != window.height) {
            layout(0, 0, window.width, window.height)
            val insets = ViewCompat.getRootWindowInsets(window)?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            edges.set(
                (insets?.left ?: 0).toFloat(),
                (insets?.top ?: 0).toFloat(),
                (width - (insets?.right ?: 0)).toFloat(),
                (height - (insets?.bottom ?: 0)).toFloat(),
            )
            edges.inset(EDGE_DP * dp, EDGE_DP * dp)
            left.fit(window, edges, dp)
            right.fit(window, edges, dp)
        }
        if (!::ribbon.isInitialized || ringColor != color) {
            ringColor = color
            tip.color = ColorUtils.blendARGB(color, Color.WHITE, 0.8f)
            ribbon = makeRibbon(color)
            val clear = ColorUtils.setAlphaComponent(color, 0)
            light.shader = RadialGradient(0f, 0f, 1f, intArrayOf(color, ColorUtils.setAlphaComponent(color, 70), clear), floatArrayOf(0f, 0.34f, 1f), Shader.TileMode.CLAMP)
            beam.shader = LinearGradient(0f, 0f, 0f, -1f, intArrayOf(Color.WHITE, color, clear), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
        }
        if (host == null) {
            this.orb = orb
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

    override fun onDraw(canvas: Canvas) {
        if (burst <= 0f || burst >= 1f) return
        orb.getLocationInWindow(origin)
        val radius = orb.width / 2f
        val cx = origin[0] + radius
        val cy = origin[1] + orb.height / 2f
        canvas.withTranslation(cx, cy) { drawJets(this, radius) }
        if (radius <= 0f || edges.isEmpty) return
        left.trace(cx, cy, radius)
        right.trace(cx, cy, radius)

        // The tail follows the same clock a beat behind, drawing in as the two heads come to rest.
        val head = travel(burst)
        val tail = travel(burst - (1f - ARRIVAL))
        val settle = ((burst - ARRIVAL) / (1f - ARRIVAL)).coerceAtLeast(0f)
        val strength = min(1f, burst / 0.065f) * (1f - settle * settle * (3f - 2f * settle))
        trail.alpha = (255 * strength).toInt()
        drawTrail(canvas, left.measure, tail, head, settle)
        drawTrail(canvas, right.measure, tail, head, settle)
    }

    // Bend one feathered strip around the path, narrowing both its bright spine and its light toward the tail.
    private fun drawTrail(canvas: Canvas, path: PathMeasure, tail: Float, head: Float, settle: Float) {
        val length = path.length
        for (i in 0..STEPS) {
            val t = i.toFloat() / STEPS
            if (!path.getPosTan(length * (tail + (head - tail) * t), position, tangent)) return
            val half = (3f + (HALF_WIDTH_DP - 3f) * t) * dp
            val dx = tangent[1] * half
            val dy = -tangent[0] * half
            mesh[i * 4] = position[0] - dx
            mesh[i * 4 + 1] = position[1] - dy
            mesh[i * 4 + 2] = position[0] + dx
            mesh[i * 4 + 3] = position[1] + dy
        }
        canvas.drawBitmapMesh(ribbon, 1, STEPS, mesh, 0, null, 0, trail)
        canvas.withTranslation(position[0], position[1]) {
            val glow = (16f + 12f * settle) * dp
            light.alpha = trail.alpha
            withScale(glow, glow) { drawRect(-1f, -1f, 1f, 1f, light) }
            tip.alpha = trail.alpha
            drawCircle(0f, 0f, 2.3f * dp * (1f - settle), tip)
        }
    }

    private fun makeRibbon(color: Int): Bitmap {
        val half = 48
        val width = half * 2 + 1
        val pixels = IntArray(width * STEPS)
        for (x in 0 until width) {
            val across = abs(x - half).toFloat() / half
            val core = (1f - 9f * across).coerceAtLeast(0f)
            val glow = (1f - across).pow(3)
            val opacity = min(1f, 0.45f * glow + 0.95f * core)
            for (y in 0 until STEPS) {
                val along = y.toFloat() / (STEPS - 1)
                val shade = ColorUtils.blendARGB(color, Color.WHITE, 0.7f * core * along * along)
                pixels[y * width + x] = ColorUtils.setAlphaComponent(shade, (255 * opacity * along).toInt())
            }
        }
        return Bitmap.createBitmap(pixels, width, STEPS, Bitmap.Config.ARGB_8888)
    }

    internal class Orbit(private val side: Float) {
        private val path = Path()
        val measure = PathMeasure()
        private var edge = 0f
        private var top = 0f
        private var bottom = 0f
        private var finish = 0f
        private var lower = 0f
        private var upper = 0f
        private var startX = Float.NaN
        private var startY = Float.NaN

        fun fit(window: View, bounds: RectF, dp: Float) {
            edge = if (side < 0f) bounds.left else bounds.right
            top = bounds.top
            bottom = bounds.bottom
            finish = window.width / 2f
            lower = 24f * dp
            upper = lower
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val insets = window.rootWindowInsets
                val foot = if (side < 0f) RoundedCorner.POSITION_BOTTOM_LEFT else RoundedCorner.POSITION_BOTTOM_RIGHT
                val crown = if (side < 0f) RoundedCorner.POSITION_TOP_LEFT else RoundedCorner.POSITION_TOP_RIGHT
                // A tighter turn than the strip's half-width would fold the mesh back on itself.
                insets?.getRoundedCorner(foot)?.let { lower = (it.radius - EDGE_DP * dp).coerceAtLeast(HALF_WIDTH_DP * dp) }
                insets?.getRoundedCorner(crown)?.let { upper = (it.radius - EDGE_DP * dp).coerceAtLeast(HALF_WIDTH_DP * dp) }
            }
            startX = Float.NaN
        }

        // Follow the moving button until its cradle settles. The launch joins the bottom edge tangentially.
        fun trace(cx: Float, cy: Float, radius: Float) {
            val x = cx + side * 0.6f * radius
            val y = cy + 0.8f * radius
            if (startX == x && startY == y) return
            startX = x
            startY = y
            val room = (bottom - top) / 2f
            val foot = min(lower, min(room, abs(edge - x) * 0.5f))
            val crown = min(upper, min(room, abs(edge - finish)))
            val run = side * min(abs(edge - x) - foot, (bottom - y).coerceAtLeast(radius) * 1.65f)
            path.rewind()
            path.moveTo(x, y)
            path.cubicTo(x + 0.24f * run, y + (bottom - y) * 0.68f, x + 0.5f * run, bottom, x + run, bottom)
            val lowX = edge - side * foot
            path.lineTo(lowX, bottom)
            path.arcTo(lowX - foot, bottom - 2 * foot, lowX + foot, bottom, 90f, -90f * side, false)
            path.lineTo(edge, top + crown)
            val highX = edge - side * crown
            path.arcTo(highX - crown, top, highX + crown, top + 2 * crown, 90f - 90f * side, -90f * side, false)
            path.lineTo(finish, top)
            measure.setPath(path, false)
        }
    }

    internal companion object {
        private const val EDGE_DP = 4f
        private const val HALF_WIDTH_DP = 14f
        private const val STEPS = 64
        private const val ARRIVAL = 0.8f

        // Launch with momentum, gather speed on the sides, brake to zero at the meeting point.
        fun travel(progress: Float): Float {
            val t = (progress / ARRIVAL).coerceIn(0f, 1f)
            return t * (0.6f + t * (1.8f - 1.4f * t))
        }
    }
}
