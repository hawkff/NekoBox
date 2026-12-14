package xyz.nekobyte.nekobox.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.core.graphics.withClip
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The black hole at the heart of the connect button: its horizon, the lensed halo of its accretion disk, and the disk
 * itself seen nearly edge on, the far half behind the horizon and the near half across it. The disk goes from orange
 * to blue with the hue, and its streaks turn with the spin. A burst throws jets along the poles, an X-ray ring out to
 * the rim and a flash at the core. Sizes are fractions of the orb's radius. The disk comes from textures made once per
 * size: a still glow, brighter on the side coming towards us, and the streaks, which turn; one pair a color.
 */
internal class BlackHole {
    /** Whether the orb sits on a dark theme: light ones take the saturated end of each color for what glows. */
    var dark = true

    private var made = 0f
    private val glow = arrayOfNulls<Bitmap>(2)
    private val streaks = arrayOfNulls<Bitmap>(2)
    private val halos = arrayOfNulls<Shader>(2)
    private val lenses = arrayOfNulls<Shader>(2)
    private val bloom = arrayOfNulls<Shader>(2)

    // The far side bends above the shadow and narrows into the plane of the disk.
    private val arch = Path().apply {
        moveTo(-0.65f, 0f)
        cubicTo(-0.35f, -0.035f, -0.42f, -0.386f, -0.026f, -0.386f)
        cubicTo(0.315f, -0.386f, 0.305f, -0.043f, 0.61f, 0f)
        cubicTo(0.25f, -0.014f, 0.286f, -0.27f, 0f, -0.27f)
        cubicTo(-0.29f, -0.27f, -0.26f, -0.01f, -0.65f, 0f)
        close()
    }
    private var flashShader: Shader? = null
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val horizon = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val matrix = Matrix()

    fun draw(canvas: Canvas, cx: Float, cy: Float, radius: Float, hue: Float, spin: Float, inversion: Float, burst: Float) {
        if (radius <= 0f) return
        if (made != radius) make(radius)
        canvas.withTranslation(cx, cy) {
            rotate(TILT)
            // The disk tips face-on and folds through the center. Scale the textures, not their cache key.
            val fold = if (burst < 0f) sin(inversion * Math.PI).toFloat() else 0f
            val span = 1f - 0.72f * fold + 0.18f * inversion
            val depth = span * (ASPECT + (1f - ASPECT) * fold)
            val turn = spin + 280f * inversion
            val shadow = radius * (1f - inversion)
            if (shadow > 0f) {
                withScale(shadow, shadow) {
                    for (i in 0..1) {
                        val share = if (i == 0) 1 - hue else hue
                        if (share < 0.01f) continue
                        fill.shader = bloom[i]
                        fill.alpha = (share * 255).toInt()
                        drawCircle(0f, 0f, 0.64f, fill)
                        fill.shader = lenses[i]
                        drawPath(arch, fill)
                        // The underside is a much fainter second image of the disk.
                        fill.alpha = (share * 104).toInt()
                        withScale(1f, -0.86f) { drawPath(arch, fill) }
                    }
                }
            }
            withClip(-radius, -radius, radius, 0f) { disk(this, hue, turn, span, depth) }
            if (shadow > 0f) {
                drawCircle(0f, 0f, shadow * HORIZON, horizon)
                stroke.strokeWidth = shadow * HALO_WIDTH
                for (i in 0..1) {
                    val share = if (i == 0) 1 - hue else hue
                    if (share < 0.01f) continue
                    stroke.shader = halos[i]
                    stroke.alpha = (share * 255).toInt()
                    drawCircle(0f, 0f, shadow * HALO, stroke)
                }
                stroke.shader = null
            }
            withClip(-radius, 0f, radius, radius) { disk(this, hue, turn, span, depth) }
            if (inversion > 0f) {
                val core = radius * inversion * inversion
                fill.shader = flashShader
                fill.alpha = (255 * inversion).toInt()
                withScale(core, core) { drawCircle(0f, 0f, 1f, fill) }
                fill.shader = null
                fill.color = Color.WHITE
                drawCircle(0f, 0f, core * HORIZON, fill)
            }
        }
        if (burst in 0f..1f) rings(canvas, cx, cy, radius, burst)
    }

    private fun disk(canvas: Canvas, hue: Float, spin: Float, span: Float, depth: Float) {
        for (i in 0..1) {
            val share = if (i == 0) 1 - hue else hue
            if (share < 0.01f) continue
            bitmapPaint.alpha = (share * 255).toInt()
            // Each color's textures are made the first time it shows: off needs only the orange.
            val bitmap = glow[i] ?: texture(i, still = true).also { glow[i] = it }
            val turning = streaks[i] ?: texture(i, still = false).also { streaks[i] = it }
            val half = bitmap.width / 2f
            matrix.setTranslate(-half, -half)
            matrix.postScale(span, depth)
            canvas.drawBitmap(bitmap, matrix, bitmapPaint)
            matrix.setTranslate(-half, -half)
            matrix.postRotate(spin)
            matrix.postScale(span, depth)
            canvas.drawBitmap(turning, matrix, bitmapPaint)
        }
    }

    // The X-ray front running out to the rim, a fainter echo behind it, and the flash at the core.
    private fun rings(canvas: Canvas, cx: Float, cy: Float, radius: Float, burst: Float) {
        val run = 1 - (1 - min(1f, burst / 0.6f)).pow(3)
        val strength = (1 - run).pow(0.7f) * (if (burst < 0.6f) 1f else max(0f, 1 - (burst - 0.6f) / 0.3f))
        if (strength > 0f) {
            val front = radius * (HORIZON + (0.95f - HORIZON) * run)
            stroke.color = if (dark) XRAY else BLUE_EDGE
            stroke.strokeWidth = radius * 0.05f
            stroke.alpha = (strength * 255).toInt()
            canvas.drawCircle(cx, cy, front, stroke)
            stroke.strokeWidth = radius * 0.022f
            stroke.alpha = (0.3f * strength * 255).toInt()
            canvas.drawCircle(cx, cy, front * 0.72f, stroke)
        }
        val flash = if (burst < 0.1f) burst / 0.1f else max(0f, 1 - (burst - 0.1f) / 0.35f)
        if (flash > 0f) {
            fill.shader = flashShader
            fill.alpha = (flash * 255).toInt()
            val reach = radius * (0.22f + 0.45f * min(1f, burst / 0.45f))
            canvas.withTranslation(cx, cy) { withScale(reach, reach) { drawCircle(0f, 0f, 1f, fill) } }
            fill.shader = null
        }
    }

    private fun make(radius: Float) {
        made = radius
        glow.fill(null)
        streaks.fill(null)
        for ((i, colors) in listOf(ORANGE, BLUE).withIndex()) {
            val bright = if (dark) colors[2] else blend(colors[1], colors[2], 0.4f)
            val dim = if (dark) colors[1] else colors[0]
            val clear = withAlpha(colors[0], 0f)
            bloom[i] = RadialGradient(
                0f,
                0f,
                0.64f,
                intArrayOf(withAlpha(dim, 0.4f), withAlpha(dim, 0.15f), clear),
                floatArrayOf(0.38f, 0.6f, 1f),
                Shader.TileMode.CLAMP,
            )
            lenses[i] = RadialGradient(
                -0.042f,
                0f,
                0.56f,
                intArrayOf(bright, colors[1], withAlpha(dim, 0.72f), withAlpha(dim, 0.18f), clear),
                floatArrayOf(0.43f, 0.52f, 0.6f, 0.72f, 1f),
                Shader.TileMode.CLAMP,
            )
            halos[i] = LinearGradient(
                -radius * HALO,
                -radius * HALO,
                radius * HALO,
                radius * HALO,
                intArrayOf(bright, colors[1], withAlpha(dim, 0.48f)),
                floatArrayOf(0.1f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        flashShader = RadialGradient(0f, 0f, 1f, intArrayOf(Color.WHITE, withAlpha(if (dark) XRAY else BLUE_MID, 0.5f), Color.TRANSPARENT), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
    }

    /**
     * One color's disk in its own plane, centered in a square. The still glow falls off outwards and is brighter on
     * the left, the side turning towards us; the streaks are what turns.
     */
    private fun texture(palette: Int, still: Boolean): Bitmap {
        val radius = made
        val colors = if (palette == 0) ORANGE else BLUE
        val side = max(2, (radius * OUTER * 2).toInt() + 2)
        val pixels = IntArray(side * side)
        val centre = side / 2f
        for (y in 0 until side) {
            for (x in 0 until side) {
                val dx = (x + 0.5f - centre) / radius
                val dy = (y + 0.5f - centre) / radius
                val r = sqrt(dx * dx + dy * dy)
                val f = (r - INNER) / (OUTER - INNER)
                if (f !in -0.18f..1f) continue
                val body = (1 - f).pow(1.25f) * (f / 0.055f).coerceIn(0f, 1f)
                val intensity = if (still) {
                    val halo = (1f - abs(f) / 0.18f).coerceAtLeast(0f)
                    val lanes = 0.72f + 0.14f * sin(f * 42f) + 0.08f * sin(f * 85f)
                    (body * lanes + halo * 0.29f) * (1 - 0.54f * dx / OUTER)
                } else {
                    val theta = atan2(dy, dx)
                    val winding = theta + f * 3f
                    val arc = 0.5f + 0.32f * sin(3 * winding) + 0.18f * sin(8 * winding + f * 12f)
                    body * arc * (0.53f + 0.27f * sin(64f * f + 2 * theta))
                }
                pixels[y * side + x] = shade(colors, intensity)
            }
        }
        return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
    }

    // Edge to middle to core with [intensity], and as opaque as it is bright.
    private fun shade(colors: IntArray, intensity: Float): Int {
        val t = intensity.coerceIn(0f, 1f)
        val low = t < 0.5f
        val from = if (low) colors[0] else colors[1]
        val to = if (low) colors[1] else colors[2]
        val k = if (low) t * 2 else t * 2 - 1
        val alpha = (min(1f, intensity * 1.15f) * 255).toInt()
        return Color.argb(
            alpha,
            (Color.red(from) + (Color.red(to) - Color.red(from)) * k).toInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * k).toInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * k).toInt(),
        )
    }

    private fun blend(from: Int, to: Int, k: Float) = Color.rgb(
        (Color.red(from) + (Color.red(to) - Color.red(from)) * k).toInt(),
        (Color.green(from) + (Color.green(to) - Color.green(from)) * k).toInt(),
        (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * k).toInt(),
    )

    private fun withAlpha(color: Int, alpha: Float) = Color.argb((alpha * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    companion object {
        // Edge, middle and core of each disk; the blue is the light of a connected orb.
        private val ORANGE = intArrayOf(Color.rgb(176, 58, 22), Color.rgb(255, 152, 56), Color.rgb(255, 240, 200))
        private val BLUE = intArrayOf(Color.rgb(38, 72, 206), Color.rgb(92, 182, 255), Color.rgb(232, 246, 255))
        val BLUE_EDGE = BLUE[0]
        val BLUE_MID = BLUE[1]
        private val XRAY = Color.rgb(210, 236, 255)

        private const val HORIZON = 8.6f / 36
        private const val HALO = 9.35f / 36
        private const val HALO_WIDTH = 0.84f / 36
        private const val INNER = 11.6f / 36
        private const val OUTER = 27.5f / 36
        private const val ASPECT = 0.27f

        // The disk leans a little, as one seen from just above its plane would.
        const val TILT = -9f
    }
}
