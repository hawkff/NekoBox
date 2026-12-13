package xyz.nekobyte.nekobox.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.ColorUtils.blendARGB
import androidx.core.graphics.withRotation
import androidx.core.graphics.withSave
import androidx.core.graphics.withTranslation
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.widget.CheckCat.Pose
import xyz.nekobyte.nekobox.widget.glass.Glass
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** One coat, face and set of paws for both the seated kitten and its gallop. Times are in seconds. */
internal class CheckCatArt(context: Context) {
    private val paper = Glass.canvasColor(context)
    private val foreground = context.getColorAttr(com.google.android.material.R.attr.colorOnSurface)
    private val dark = ColorUtils.calculateLuminance(paper) < ColorUtils.calculateLuminance(foreground)
    private val light = if (dark) foreground else paper
    private val accent = context.getColorAttr(R.attr.primaryOrTextPrimary)
    private val honey = context.getColorAttr(R.attr.statusConnectingColor)
    private val rose = blendARGB(context.getColorAttr(R.attr.testFailColor), light, 0.48f)
    private val ink = blendARGB(if (dark) paper else foreground, accent, 0.1f)
    private val fur = blendARGB(accent, light, if (dark) 0.17f else 0.34f)
    private val shade = blendARGB(fur, ink, 0.23f)
    private val stripe = blendARGB(accent, ink, 0.46f)
    private val cream = blendARGB(light, honey, 0.12f)
    private val pearl = blendARGB(cream, stripe, 0.24f)
    private val leaf = blendARGB(context.getColorAttr(R.attr.testAvailableColor), ink, 0.26f)
    private val glaze = blendARGB(ink, accent, 0.4f)
    private val ground = ColorUtils.setAlphaComponent(foreground, 41)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val contour = Path()

    /** Draw in a 240 by 120 viewport. A missing tap leaves only the idle motion. */
    fun draw(canvas: Canvas, pose: Pose, t: Float, tapAge: Float = Float.NaN, blinkOnly: Boolean = false) {
        if (pose == Pose.RUNNING) {
            canvas.running(t)
        } else {
            canvas.sitting(pose, t, tapAge, blinkOnly)
            canvas.withTranslation(4f, 0f) { ramen(t) }
        }
    }

    private fun Canvas.sitting(pose: Pose, t: Float, tapAge: Float, blinkOnly: Boolean) {
        val waiting = pose == Pose.WAITING
        val sniff = if (waiting) pulse(t % 3.8f, 0f, 0.36f) + 0.75f * pulse(t % 3.8f, 0.41f, 0.3f) else 0f
        val breath = sin(t * TAU / 3.2f)
        // Compress against the floor, leave it for a short ballistic arc, then absorb the landing.
        val tap = if (tapAge >= 0f && tapAge < BLINK) tapAge else BLINK
        val flight = ((tap - 0.08f) / 0.25f).coerceIn(0f, 1f)
        val lift = 4 * flight * (1 - flight)
        val squash = pulse(tap, 0f, 0.1f) + 0.8f * pulse(tap, 0.31f, 0.14f)
        val flick = pulse(tap, 0.1f, 0.28f) - 0.46f * pulse(tap, 0.34f, 0.26f)
        val blink = if (blinkOnly) 1f else minOf(1f, tap / 0.06f, (BLINK - tap) / 0.1f)
        val closed = if (pose == Pose.CONTENT) 1 - blink else maxOf(blink, pulse(t % 4.7f, 2.2f, 0.2f))
        val sway = sin(t * TAU / 4.2f)
        oval(85f, FLOOR, 46 - 9 * lift, 3.8f - lift, ground)
        withSave {
            translate(0f, -10 * lift)
            scale(1 + 0.04f * squash, 1 - 0.065f * squash, 89f, FLOOR)
            tail(42 + 3 * sway + 3 * flick, 64 + 4 * sin(t * TAU / 4.2f - 0.9f) - 11 * flick)
            withSave {
                scale(1 + 0.009f * breath, 1 + 0.016f * breath - 0.034f * sniff, 88f, FLOOR)
                fill(BODY, fur)
                fill(FLANK, shade)
                fill(HIP_STRIPES, stripe)
                fill(BIB, cream)
                fill(RUFF, pearl)
                stroke(HAUNCH, ink, 1.85f)
                stroke(BODY, ink, 2.2f)
            }
            paw(78f, FLOOR, false)
            paw(114 + 3 * lift, FLOOR + 1.5f * lift, true)
            withRotation(8 * lift, 95f, 85f) {
                fill(FORELEG, fur)
                fill(SOCK, cream)
                stroke(FORELEG, ink, 2f)
                stroke(TOES, stripe, 1.25f)
            }
            val angle = when (pose) {
                Pose.WAITING -> 11 + 6 * sniff
                Pose.ALERT -> -6f
                else -> -2 + 2 * sway
            }
            val x = if (waiting) 104 + 5 * sniff else 98 + sway
            val y = if (waiting) 55 + 5 * sniff else 51f
            withTranslation(x, y - breath) {
                rotate(angle - 3 * lift + 2 * squash)
                head(pose, closed, 10 * pulse(t % 5.3f, 1.4f, 0.24f) + 9 * flick)
            }
        }
    }

    // Bend the curl toward the white tip without moving the base off the floor.
    private fun Canvas.tail(x: Float, y: Float) {
        contour.rewind()
        contour.moveTo(68f, 95f)
        contour.cubicTo(48f, 97f, 35f, 94f, 35f, 82f)
        contour.cubicTo(35f, 77f, x - 10, y + 8, x - 5, y + 8)
        contour.cubicTo(x + 10, y + 14, x + 12, y - 6, x - 5, y - 6)
        contour.cubicTo(x - 17, y - 6, 20f, y + 2, 20f, 82f)
        contour.cubicTo(20f, 103f, 40f, 111f, 69f, 106f)
        fill(contour, fur)
        fill(TAIL_BANDS, stripe)
        withTranslation(x, y) { fill(TIP, cream) }
        stroke(contour, ink, 2.2f)
    }

    private fun Canvas.head(pose: Pose, closed: Float, twitch: Float) {
        val alert = pose == Pose.ALERT
        val running = pose == Pose.RUNNING
        withRotation(if (running) -15f else -twitch, -20f, -11f) {
            outline(EAR, fur)
            fill(INNER_EAR, rose)
        }
        withSave {
            scale(-1f, 1f)
            rotate(if (running) 12f else twitch * 0.35f, -20f, -11f)
            outline(EAR, shade)
            fill(INNER_EAR, rose)
        }
        fill(FACE, fur)
        fill(CHEEK, shade)
        fill(MASK, stripe)
        fill(BLAZE, cream)
        stroke(FACE, ink, 2.2f)
        oval(-14.5f, 9.5f, 4.1f, 2.2f, rose)
        oval(22.5f, 8.5f, 3.1f, 1.9f, rose)
        stroke(WHISKERS, foreground, 1.55f)
        val gaze = if (pose == Pose.WAITING || running) 1.25f else 0f
        eye(-6f + gaze, 1.8f, if (alert) 1.12f else 1f, closed)
        eye(15f + gaze, 1.2f, if (alert) 1.01f else 0.91f, closed)
        fill(NOSE, ink)
        if (alert) oval(6.5f, 13.5f, 2.1f, 2.5f, ink) else stroke(SMILE, ink, 1.65f)
    }

    private fun Canvas.eye(x: Float, y: Float, size: Float, closed: Float) {
        withTranslation(x, y) {
            scale(size, size)
            if (closed > 0.1f) stroke(LID, ink, 2.5f, closed)
            if (closed < 0.95f) {
                scale(1f, 1 - closed)
                oval(0f, 0f, 4.65f, 5.8f, ink)
                fill(IRIS, shade)
                oval(-1.3f, -2f, 1.65f, 1.65f, light)
                oval(1.7f, 1.8f, 0.72f, 0.72f, light)
            }
        }
    }

    private fun Canvas.running(t: Float) {
        val cycle = t / STRIDE % 1f
        val w = TAU * cycle
        val reach = cos(w)
        // Two suspension phases per bound. Weight passes from the shoulders to the hips.
        val rise = 2.5f * reach + 4 * cos(2 * w)
        val pitch = sin(w)
        val hip = 90 - 5 * reach
        val shoulder = 142 + 5 * reach
        val hipY = 64 - rise - 3 * pitch
        val shoulderY = 66 - rise + 3 * pitch
        oval(117f, FLOOR, 57 - 10 * reach, 3.6f - 0.16f * rise, ground)
        // The ground travels at the paws' speed during contact, fading to a point at either end.
        for (i in 0..2) {
            val p = (cycle + i / 3f) % 1f
            oval(216 - 192 * p, FLOOR, 16 * sin(p * TAU / 2), 1.3f, ground)
        }
        leg(hip, hipY, w + 0.57f, false, true)
        leg(shoulder, shoulderY, w + 0.57f, true, true)
        withTranslation(hip, hipY - 7) {
            withRotation(7 * sin(w - 0.7f)) {
                fill(PLUME, fur)
                fill(PLUME_BANDS, stripe)
                fill(PLUME_TIP, cream)
                stroke(PLUME, ink, 2.2f)
            }
        }
        withTranslation(0f, -rise) {
            rotate(6.5f * pitch, 116f, 64f)
            scale(1 + 0.16f * reach, 1 - 0.1f * reach, 116f, 64f)
            fill(BACK, fur)
            fill(BELLY, pearl)
            fill(SADDLE, stripe)
            stroke(BACK, ink, 2.2f)
        }
        leg(hip, hipY, w - 0.16f, false, false)
        leg(shoulder, shoulderY, w - 0.16f, true, false)
        withTranslation(shoulder + 24, 53 - 2 * cos(w - 0.42f) - 1.5f * cos(2 * w - 0.5f)) {
            rotate(3 + 4 * sin(w - 0.38f))
            scale(0.9f, 0.9f)
            head(Pose.RUNNING, pulse(t % 3.6f, 2.1f, 0.16f), 0f)
        }
    }

    /** Opposite pairs gather and extend. The elbow folds back, the knee forward; only the toes meet the floor. */
    private fun Canvas.leg(x: Float, y: Float, phase: Float, front: Boolean, far: Boolean) {
        val direction = if (front) 1f else -1f
        val reach = cos(phase)
        val contact = direction * sin(phase)
        val lift = ((0.75f - contact) / 0.75f).coerceIn(0f, 1f)
        val footX = (if (front) 142 else 90) + direction * reach * (31 + 8 * reach)
        val footY = FLOOR - lift * (if (front) 24 + 3 * reach else 18 + 10 * reach)
        val wristY = footY - 5
        val jointX = (x + footX) / 2 - direction * (10 - 5 * reach)
        val jointY = (y + wristY) / 2 + (if (front) -2 else 2)
        val thigh = if (front) 9f else 13f
        contour.rewind()
        contour.moveTo(x - thigh, y)
        contour.cubicTo(x - thigh, y + 9, jointX - 7, jointY - 5, jointX - 6, jointY + 2)
        contour.quadTo(jointX - 6, jointY + 6, footX - 5, wristY + 2)
        contour.lineTo(footX + 5, wristY)
        contour.quadTo(jointX + 6, jointY + 4, jointX + 6, jointY)
        contour.cubicTo(jointX + 7, jointY - 5, x + thigh, y + 8, x + thigh, y)
        outline(contour, if (far) stripe else fur)
        paw(footX, footY, far)
    }

    private fun Canvas.paw(x: Float, y: Float, far: Boolean) {
        withTranslation(x, y) {
            outline(PAW, if (far) pearl else cream, 1.8f)
            stroke(CLAWS, stripe, 1.15f)
        }
    }

    private fun Canvas.ramen(t: Float) {
        oval(175f, FLOOR, 34f, 3.5f, ground)
        for (i in 0..2) {
            val p = (t / 2.6f + i / 3f) % 1f
            withTranslation(157 + 13f * i + 2 * sin(p * TAU), 71 - 22 * p) {
                scale(if (i == 1) -1f else 1f, 0.6f + 0.55f * p)
                stroke(STEAM, foreground, 2.6f, 0.36f * sin(p * TAU / 2))
            }
        }
        outline(FOOT, glaze, 1.8f)
        fill(BOWL, cream)
        fill(BOWL_SHADE, pearl)
        fill(BAND, glaze)
        stroke(BOWL, ink, 2.2f)
        stroke(WAVES, cream, 1.6f)
        oval(175f, 84f, 34f, 7.3f, ink)
        oval(175f, 84f, 31.7f, 5.7f, honey)
        stroke(STICKS, ink, 4.2f)
        stroke(STICKS, honey, 1.5f)
        outline(NORI, leaf, 1.65f)
        fill(NOODLES, honey)
        stroke(STRANDS, cream, 1.8f)
        withRotation(-25f, 161f, 79f) {
            oval(161f, 79f, 9.5f, 10.8f, ink)
            oval(161f, 79f, 8f, 9.3f, cream)
            oval(161.5f, 80.5f, 5f, 5.3f, honey)
        }
        stroke(SCALLIONS, leaf, 3f)
        stroke(RIM, ink, 3.8f)
        stroke(RIM, cream, 1.6f)
    }

    private fun Canvas.oval(x: Float, y: Float, rx: Float, ry: Float, @ColorInt color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        drawOval(x - rx, y - ry, x + rx, y + ry, paint)
    }

    private fun Canvas.fill(path: Path, @ColorInt color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        drawPath(path, paint)
    }

    private fun Canvas.stroke(path: Path, @ColorInt color: Int, width: Float, alpha: Float = 1f) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.color = color
        paint.alpha = (alpha * 255).toInt()
        drawPath(path, paint)
    }

    private fun Canvas.outline(path: Path, @ColorInt color: Int, width: Float = 2.2f) {
        fill(path, color)
        stroke(path, ink, width)
    }

    companion object {
        const val WIDTH = 240f
        const val HEIGHT = 120f
        const val BLINK = 0.6f
        const val STRIDE = 0.52f
        private const val FLOOR = 111f
        private const val TAU = (PI * 2).toFloat()

        private fun pulse(t: Float, start: Float, duration: Float): Float {
            val p = (t - start) / duration
            return if (p <= 0f || p >= 1f) 0f else 0.5f - 0.5f * cos(TAU * p)
        }

        private val EAR = catPath("M-28 -4 C-29 -12 -29 -24 -26 -30 Q-25 -33 -22 -31 Q-14 -27 -7 -16 L-12 -7 Z")
        private val INNER_EAR = catPath("M-24.5 -9 Q-26 -19 -23 -25 Q-16 -21 -13 -14 Z")
        private val FACE = catPath(
            "M-28 -5 C-26 -14 -16 -21 -6 -21 Q-9 -23 -9 -25 Q-3 -25 1 -22 Q1 -25 4 -26 L7 -21 " +
                "C19 -20 27 -12 29 -2 Q30 3 32 5 L29 6 L31 10 L27 10 C23 20 12 23 0 23 " +
                "Q-19 23 -27 13 L-32 12 L-29 8 L-33 7 Q-29 2 -28 -5 Z",
        )
        private val CHEEK = catPath("M-28 -5 Q-26 13 -7 17 L3 23 Q-19 23 -27 13 L-32 12 L-29 8 L-33 7 Q-29 2 -28 -5 Z")
        private val MASK = catPath(
            "M-26 -10 Q-22 -15 -16 -18 C-15 -13 -8 -9 -12 -8 Q-19 -9 -26 -10 Z " +
                "M-29 -1 L-27 -6 Q-9 -3 -17 -1 Z M-6 -21 Q-4 -9 0 -12 Q2 -14 0 -22 Z M6 -21 Q9 -10 12 -14 L13 -20 Z",
        )
        private val BLAZE = catPath(
            "M-20 15 C-11 13 -5 9 0 5 C4 2 3 -7 6 -7 C9 -7 8 2 12 4 C16 8 24 10 27 10 " +
                "C23 20 12 23 0 23 Q-12 23 -20 15 Z",
        )
        private val LID = catPath("M-4.7 2 Q-0.4 -4 4.4 1.5")
        private val IRIS = catPath("M-3.3 1 Q0 5 3.3 1 Q2.5 4.6 0 4.6 Q-2.6 4.6 -3.3 1 Z")
        private val NOSE = catPath("M3.3 8 Q3 6.4 6.4 6.4 Q10 6.4 9.5 8 Q6.5 13 3.3 8 Z")
        private val SMILE = catPath("M6.5 9 L6.5 11 Q4 15 0 12 M6.5 11 Q10 15 13 11.6")
        private val WHISKERS = catPath("M-22 6 Q-32 2 -41 3 M-22 10 Q-32 10 -40 14 M26 5 L40 2 M26 9 Q34 9 38 11")

        private val BODY = catPath("M55 103 C46 85 60 66 79 58 L104 54 Q117 65 116 84 L119 107 Q99 112 72 110 Q59 110 55 103 Z")
        private val FLANK = catPath("M53 88 Q60 107 78 101 L94 108 Q62 115 55 103 Q52 98 53 88 Z")
        private val HIP_STRIPES = catPath("M59 74 Q62 70 66 67 Q81 78 73 77 Z M53 85 L56 78 Q73 84 66 85 Z")
        private val BIB = catPath("M83 64 Q108 69 110 60 Q117 69 116 84 L119 106 L102 107 Q101 91 91 84 L95 84 Z")
        private val RUFF = catPath("M81 63 L107 59 L114 75 Q102 82 90 76 Z")
        private val HAUNCH = catPath("M64 82 C77 77 88 87 81 101")
        private val FORELEG = catPath("M87 84 Q89 90 89 105 Q89 111 94 111 L104 111 Q110 110 106 105 L102 101 Q99 91 101 85")
        private val SOCK = catPath("M89 99 Q96 102 101 97 L102 101 L106 105 Q110 110 104 111 L94 111 Q89 111 89 105 Z")
        private val TOES = catPath("M97 110 L97 107 M102 110 Q102 108 101 107")
        private val PAW = catPath("M-7 -4 C-7 -12 5 -12 8 -5 Q11 0 5 0 L-2 0 Q-7 0 -7 -4 Z")
        private val CLAWS = catPath("M1 -1 L1 -3.5 M5 -1 Q5 -3 4 -4")
        private val TAIL_BANDS = catPath("M20 82 Q27 85 35 81 L36 88 Q27 92 21 89 Z M27 99 Q34 99 39 92 L46 95 Q42 103 34 104 Z")
        private val TIP = catPath("M-5 8 C10 14 12 -6 -5 -6 Q-9 1 -5 8 Z")

        private val BACK = catPath("M75 64 C75 44 102 40 122 44 Q145 50 157 45 L160 66 Q154 89 123 79 C104 73 100 85 84 79 Q75 76 75 64 Z")
        private val BELLY = catPath("M94 78 Q127 77 141 60 L160 59 L160 66 Q154 89 123 79 Q106 75 94 78 Z")
        private val SADDLE = catPath("M87 48 L99 44 Q106 64 99 59 Z M106 43 L116 43 Q119 68 112 61 Z M124 45 L133 46 Q131 59 127 56 Z")
        private val PLUME = catPath("M5 -4 C-21 -23 -36 2 -56 -15 C-67 -25 -76 -11 -65 -3 C-41 14 -22 -5 1 11 Z")
        private val PLUME_TIP = catPath("M-51 -12 Q-54 -13 -56 -15 C-67 -25 -76 -11 -65 -3 L-58 1 Q-53 -1 -51 -12 Z")
        private val PLUME_BANDS = catPath("M-45 5 Q-40 0 -41 -9 L-33 -10 Q-31 -2 -36 5 Z M-26 5 Q-22 0 -24 -11 L-16 -11 Q-13 -2 -18 5 Z")

        private val STEAM = catPath("M0 0 C-8 -10 8 -14 0 -26")
        private val FOOT = catPath("M162 104 L188 104 L187 110 Q175 113 163 110 Z")
        private val BOWL = catPath("M141 84 C144 115 206 115 209 84 Z")
        private val BOWL_SHADE = catPath("M145 94 Q168 111 202 87 L209 84 C206 108 161 116 145 94 Z")
        private val BAND = catPath("M143 91 Q175 101 207 91 L201 99 Q175 108 149 99 Z")
        private val WAVES = catPath("M155 98 Q160 93 165 100 Q170 94 175 101 Q180 94 185 100 Q190 93 195 98")
        private val STICKS = catPath("M178 83 L213 48 M184 84 L221 56")
        private val NORI = catPath("M181 81 L187 63 L201 69 L195 85 Z")
        private val NOODLES = catPath("M164 84 C166 69 180 72 182 76 Q193 70 201 84 Q181 92 164 84 Z")
        private val STRANDS = catPath("M167 83 Q174 68 186 84 M171 85 Q175 76 181 85 M183 78 Q191 74 197 83 M188 81 Q191 79 194 85")
        private val SCALLIONS = catPath("M172 74 L174 71 M179 76 L183 73 M187 84 L190 83 M149 81 L151 78")
        private val RIM = catPath("M142 85 C149 93 201 93 208 85")
    }
}
