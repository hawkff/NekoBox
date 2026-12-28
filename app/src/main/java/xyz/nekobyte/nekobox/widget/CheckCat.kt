package xyz.nekobyte.nekobox.widget

import android.animation.TimeAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.core.graphics.withTranslation
import xyz.nekobyte.nekobox.ktx.AnimationScaleObserver
import xyz.nekobyte.nekobox.ktx.EaseIn
import xyz.nekobyte.nekobox.ktx.EaseOut
import xyz.nekobyte.nekobox.ktx.animationsOn
import xyz.nekobyte.nekobox.widget.CheckCatArt.Companion.BLINK
import xyz.nekobyte.nekobox.widget.CheckCatArt.Companion.HEIGHT
import xyz.nekobyte.nekobox.widget.CheckCatArt.Companion.WIDTH
import kotlin.math.min

/**
 * The cat of the network checks: it sniffs a bowl of ramen while nothing runs, runs while a check
 * runs, and sits back when the answer is in, its eyes closed when all is well. A tap on a sitting cat
 * opens its eyes for a moment, or shuts them if they were open, and makes it hop and flick its tail;
 * with animations off only the eyes answer. Flat shapes in the theme's colors; still when animations
 * are off, and paused while hidden or scrolled out of view ([showing]).
 */
class CheckCat @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    enum class Pose { WAITING, RUNNING, CONTENT, ALERT }

    var pose = Pose.WAITING
        set(value) {
            if (field == value) return
            field = value
            animate().cancel()
            if (!clock.isStarted) {
                drawn = value
                alpha = 1f
                invalidate()
                return
            }
            // If the check reversed before the fade-out finished, bring the same pose back.
            if (drawn == value) {
                fadeIn()
            } else {
                animate().alpha(0f).setDuration(90).setInterpolator(EaseIn).withEndAction {
                    drawn = value
                    invalidate()
                    fadeIn()
                }.start()
            }
        }

    /** Whether any of the cat is in view: a page that scrolls it away still counts it as shown. */
    var showing = true
        set(value) {
            if (field == value) return
            field = value
            updateClock()
        }

    // The pose on screen, which follows [pose] after the cross-fade.
    private var drawn = Pose.WAITING
        set(value) {
            if (field != value) resetTap()
            field = value
        }

    private fun fadeIn() {
        animate().alpha(1f).setDuration(160).setInterpolator(EaseOut).start()
    }

    private val art = CheckCatArt(context)

    private var motion = context.animationsOn()
    private var time = 0f

    private val animationScale = AnimationScaleObserver(context) {
        motion = it
        updateClock()
        invalidate()
    }

    // When the last hop began, on the clock's time; with animations off a tap only blinks.
    private var hopStart = Float.NaN
    private var blinking = false
    private val endBlink = Runnable {
        blinking = false
        invalidate()
    }
    private val clock = TimeAnimator().apply {
        setTimeListener { _, _, delta ->
            time += animationScale.elapsedSeconds(delta)
            invalidate()
        }
    }

    init {
        setOnClickListener {
            // A tap in the air would drop the cat to the ground to hop again; one mid-blink would cut the blink short.
            if (pose == Pose.RUNNING || drawn == Pose.RUNNING || blinking || time - hopStart < BLINK) return@setOnClickListener
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (motion && clock.isStarted) {
                hopStart = time
            } else {
                blinking = true
                invalidate()
                postDelayed(endBlink, (BLINK * 1000).toLong())
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animationScale.attach()
        motion = context.animationsOn()
        updateClock()
    }

    override fun onDetachedFromWindow() {
        animationScale.detach()
        stopClock()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateClock()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // Animations may have been switched on or off while the page was away.
        if (visibility == VISIBLE) {
            motion = context.animationsOn()
            invalidate()
        }
        updateClock()
    }

    private fun updateClock() {
        val run = motion && isAttachedToWindow && isShown && showing && windowVisibility == VISIBLE
        if (run && !clock.isStarted) {
            clock.start()
        } else if (!run && (clock.isStarted || blinking)) {
            stopClock()
        }
    }

    private fun resetTap() {
        hopStart = Float.NaN
        if (blinking) {
            removeCallbacks(endBlink)
            blinking = false
            invalidate()
        }
    }

    // Resume the same stride or breath, but never replay a tap from before the cat went away.
    private fun stopClock() {
        clock.cancel()
        resetTap()
        animate().cancel()
        drawn = pose
        alpha = 1f
    }

    override fun onDraw(canvas: Canvas) {
        val scale = min(width / WIDTH, height / HEIGHT)
        if (scale <= 0f) return
        // Without motion each pose holds its most telling moment: a sniff, a stride.
        val t = if (motion) {
            time
        } else if (drawn == Pose.RUNNING) {
            0f
        } else {
            0.18f
        }
        canvas.withTranslation((width - WIDTH * scale) / 2, (height - HEIGHT * scale) / 2) {
            scale(scale, scale)
            art.draw(this, drawn, t, t - hopStart, blinking)
        }
    }
}

private val pathToken = Regex("""[MLQCZ]|-?(?:\d+\.?\d*|\.\d+)""")

/** The commands of SVG path data in absolute M, L, Q, C and Z form, the subset the cat is drawn with. */
internal fun pathCommands(data: String): List<Pair<Char, FloatArray>> {
    val tokens = pathToken.findAll(data).map { it.value }.toList()
    val commands = ArrayList<Pair<Char, FloatArray>>()
    var i = 0
    var command = 'M'
    while (i < tokens.size) {
        if (tokens[i][0].isLetter()) command = tokens[i++][0]
        val count = when (command) {
            'M', 'L' -> 2
            'Q' -> 4
            'C' -> 6
            'Z' -> 0
            else -> error("unsupported path command $command")
        }
        require(i + count <= tokens.size && (i until i + count).none { tokens[it][0].isLetter() }) { "truncated path data: $data" }
        commands += command to FloatArray(count) { tokens[i + it].toFloat() }
        i += count
        // Coordinates after a move continue the line, as in SVG.
        if (command == 'M') command = 'L'
        if (command == 'Z' && i < tokens.size && !tokens[i][0].isLetter()) error("coordinates after Z: $data")
    }
    return commands
}

internal fun catPath(data: String) = Path().apply {
    for ((command, v) in pathCommands(data)) {
        when (command) {
            'M' -> moveTo(v[0], v[1])
            'L' -> lineTo(v[0], v[1])
            'Q' -> quadTo(v[0], v[1], v[2], v[3])
            'C' -> cubicTo(v[0], v[1], v[2], v[3], v[4], v[5])
            else -> close()
        }
    }
}
