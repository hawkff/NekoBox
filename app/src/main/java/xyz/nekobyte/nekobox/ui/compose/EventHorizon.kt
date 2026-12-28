package xyz.nekobyte.nekobox.ui.compose

import android.text.format.DateFormat
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import xyz.nekobyte.nekobox.widget.BlackHole
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** The last 24 hours on one clock face: how many entries each half hour holds, and how many of them are [marked]. */
@Immutable
internal class DayDial(val all: IntArray, val marked: IntArray) {
    // Picking a half hour rebuilds the results, but must not interrupt the whole day's sweep.
    override fun equals(other: Any?) = other is DayDial && all.contentEquals(other.all) && marked.contentEquals(other.marked)
    override fun hashCode() = 31 * all.contentHashCode() + marked.contentHashCode()

    companion object {
        const val SLOTS = 48
        private const val HALF_HOUR = 30 * 60_000L
        val EMPTY = DayDial(IntArray(SLOTS), IntArray(SLOTS))

        fun slot(time: Long, zone: TimeZone = TimeZone.getDefault()) = (Math.floorMod(time + zone.getOffset(time), SLOTS * HALF_HOUR) / HALF_HOUR).toInt()

        inline fun <T> of(entries: List<T>, time: (T) -> Long, marked: (T) -> Boolean): DayDial {
            val zone = TimeZone.getDefault()
            val dial = DayDial(IntArray(SLOTS), IntArray(SLOTS))
            for (entry in entries) {
                val slot = slot(time(entry), zone)
                dial.all[slot]++
                if (marked(entry)) dial.marked[slot]++
            }
            return dial
        }
    }
}

// The rays' lengths, moving from what shows to the newest dial, so a search or a new block bends them instead of cutting.
private class Rays {
    private val from = FloatArray(DayDial.SLOTS * 2)
    private val to = FloatArray(DayDial.SLOTS * 2)
    private val progress = Animatable(1f)
    private var opened = false

    suspend fun show(dial: DayDial) {
        // Both histories start with an empty dial while their rows load.
        if (!opened && dial == DayDial.EMPTY) return
        val peak = (dial.all.maxOrNull() ?: 0).coerceAtLeast(1).toFloat()
        for (i in from.indices) from[i] = length(i)
        for (i in 0 until DayDial.SLOTS) {
            to[i] = dial.all[i] / peak
            to[i + DayDial.SLOTS] = dial.marked[i] / peak
        }
        val sweep = !opened
        progress.snapTo(0f)
        opened = true
        sweeping = sweep
        progress.animateTo(1f, tween(if (sweep) SWEEP else BEND, easing = LinearEasing))
    }

    private var sweeping = false

    // On opening they rise one after another around the clock.
    fun length(index: Int): Float {
        val late = if (sweeping) 0.55f * (index % DayDial.SLOTS) / DayDial.SLOTS else 0f
        val f = EaseOutExpo.transform(((progress.value - late) / (if (sweeping) 0.45f else 1f)).coerceIn(0f, 1f))
        return from[index] + (to[index] - from[index]) * f
    }

    private companion object {
        const val SWEEP = 1100
        const val BEND = 420
    }
}

// A drag can change the selection again before the previous ray has finished fading.
internal class RayFocus(private var selected: Int?) {
    private val from = FloatArray(DayDial.SLOTS) { 1f }

    fun select(slot: Int?, progress: Float): Boolean {
        if (slot == selected) return false
        for (i in from.indices) from[i] = alpha(i, progress)
        selected = slot
        return true
    }

    fun alpha(slot: Int, progress: Float): Float {
        val target = if (selected == null || selected == slot) 1f else 0.3f
        return from[slot] + (target - from[slot]) * progress
    }
}

private class Streak(val radius: Float, val start: Float, val sweep: Float, val width: Float, val alpha: Float, val hot: Boolean)

// Matter circling the horizon, denser and brighter close to it; the inner half turns faster, as orbits do.
private fun streaks(seed: Long, inner: Float, outer: Float, count: Int) = Random(seed).let { random ->
    List(count) {
        val near = random.nextFloat().let { it * it }
        Streak(inner + (outer - inner) * near, random.nextFloat() * 360, 6 + random.nextFloat() * 30, 0.003f + random.nextFloat() * 0.007f, 0.16f + 0.55f * (1 - near), random.nextFloat() < 0.24f)
    }
}
private val INNER_STREAKS = streaks(7, HORIZON + 0.012f, 0.56f, 170)
private val OUTER_STREAKS = streaks(11, 0.46f, DISK, 150)

internal class HorizonColors(val dark: Boolean) {
    private val disk = BlackHole.ORANGE.map { Color(it) }
    val deep = disk[0]
    val warm = disk[1]
    val hot = if (dark) disk[2] else disk[1]
    val marked = if (dark) warm else deep
    val rest = Color(if (dark) BlackHole.BLUE_MID else BlackHole.BLUE_EDGE).copy(alpha = if (dark) 0.6f else 0.45f)
}

@Composable
internal fun horizonColors(): HorizonColors {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return remember(dark) { HorizonColors(dark) }
}

/** The black hole itself, filling its square: it turns when it opens and each time [wake] changes, then comes to rest. */
@Composable
private fun Hole(wake: Any?, colors: HorizonColors, modifier: Modifier = Modifier) {
    val spin = remember { Animatable(0f) }
    LaunchedEffect(wake) { spin.animateTo(spin.value + TURN, tween(TURNING, easing = EaseOutExpo)) }
    Box(modifier) {
        Canvas(Modifier.matchParentSize()) {
            val radius = size.minDimension / 2
            // Brighter on the side that comes towards us; the light stays while the matter turns.
            val lit = center + Offset(-0.07f, -0.05f) * radius
            val glow = Brush.radialGradient(
                HORIZON to colors.warm.copy(alpha = 0.5f),
                0.56f to colors.deep.copy(alpha = 0.22f),
                1f to colors.deep.copy(alpha = 0f),
                center = lit,
                radius = radius * 0.8f,
            )
            drawCircle(glow, radius * 0.8f, lit)
        }
        // Each layer is rendered once and only turned after that: nothing is drawn again while the disk moves.
        for ((streaks, pace) in listOf(OUTER_STREAKS to 0.45f, INNER_STREAKS to 1f)) {
            Canvas(
                Modifier.matchParentSize().graphicsLayer {
                    compositingStrategy = CompositingStrategy.Offscreen
                    rotationZ = spin.value * pace
                },
            ) {
                val radius = size.minDimension / 2
                for (streak in streaks) {
                    val r = streak.radius * radius
                    drawArc(
                        (if (streak.hot) colors.hot else colors.warm).copy(alpha = streak.alpha),
                        streak.start,
                        streak.sweep,
                        false,
                        center - Offset(r, r),
                        Size(r * 2, r * 2),
                        style = Stroke(streak.width * radius, cap = StrokeCap.Round),
                    )
                }
            }
        }
        Canvas(Modifier.matchParentSize()) {
            val radius = size.minDimension / 2
            drawCircle(Color.Black, radius * HORIZON)
            drawCircle(colors.hot, radius * HORIZON, style = Stroke(radius * 0.013f))
        }
    }
}

private fun DrawScope.at(turn: Float, distance: Float) = (turn * 2 * PI - PI / 2).let { center + Offset(cos(it).toFloat(), sin(it).toFloat()) * (distance * size.minDimension / 2) }

/**
 * Blocked traffic as what it is: requests that crossed the horizon and never came back. [count] and [label] sit inside
 * the black hole; around it the day runs as a clock, a ray for each half hour, its blocked share in the disk's orange.
 * Older hours are dimmer and a star marks [now]. A new block ([newest] grows) falls in from there. A tap picks a half
 * hour ([onSelect]), a hold and a drag runs through them, a tap on the middle shows the whole day again. TalkBack
 * reads [description] and moves through the half hours as on a slider.
 */
@Composable
internal fun EventHorizon(
    dial: DayDial,
    count: Int,
    label: String,
    description: String,
    selected: Int?,
    onSelect: ((Int?) -> Unit)?,
    modifier: Modifier = Modifier,
    newest: Long = 0,
    now: Long = System.currentTimeMillis(),
    marked: Color? = null,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val colors = horizonColors()
    val orange = marked ?: colors.marked
    val time = remember(context) { DateFormat.getTimeFormat(context) }
    val picked = selected?.let { slotLabel(it, now, time) }
    val hours = remember(context) {
        val pattern = SimpleDateFormat(DateFormat.getBestDateTimePattern(Locale.getDefault(), "j"), Locale.getDefault())
        listOf(0, 12, 24, 36).map { pattern.format(slotStart(it, now)) }
    }
    val rays = remember { Rays() }
    LaunchedEffect(dial) { rays.show(dial) }
    val fall = remember { Animatable(1f) }
    var fallen by remember { mutableLongStateOf(newest) }
    LaunchedEffect(newest) {
        val fresh = newest > fallen && fallen > 0
        fallen = newest
        if (fresh) {
            fall.snapTo(0f)
            fall.animateTo(1f, tween(FALL, easing = LinearEasing))
        } else {
            fall.snapTo(1f)
        }
    }
    val focus = remember { RayFocus(selected) }
    val fade = remember { Animatable(1f) }
    LaunchedEffect(selected) {
        if (focus.select(selected, fade.value)) {
            fade.snapTo(0f)
            fade.animateTo(1f, tween(220, easing = EaseOutExpo))
        }
    }
    val current by rememberUpdatedState(selected)
    val pick by rememberUpdatedState(onSelect)
    fun choose(slot: Int?) {
        if (slot == current) return
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        pick?.invoke(slot)
    }
    val gestures = if (onSelect == null) {
        Modifier
    } else {
        Modifier
            .pointerInput(Unit) { detectTapGestures { choose(slotAt(it, size.width / 2f).takeIf { slot -> slot != current }) } }
            .pointerInput(Unit) { detectDragGesturesAfterLongPress({ choose(slotAt(it, size.width / 2f)) }) { change, _ -> slotAt(change.position, size.width / 2f)?.let(::choose) } }
    }
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val side = min(maxWidth - 80.dp, 288.dp)
        Box(
            Modifier.fillMaxWidth().height(side + 48.dp).testTag(EVENT_HORIZON).clearAndSetSemantics {
                contentDescription = description
                if (onSelect != null) {
                    if (picked != null) stateDescription = "$picked, $count"
                    progressBarRangeInfo = ProgressBarRangeInfo((selected ?: -1) + 1f, 0f..DayDial.SLOTS.toFloat(), DayDial.SLOTS - 1)
                    setProgress {
                        choose((it.roundToInt() - 1).takeIf { slot -> slot in 0 until DayDial.SLOTS })
                        true
                    }
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            val places = listOf(Alignment.TopCenter, Alignment.CenterEnd, Alignment.BottomCenter, Alignment.CenterStart)
            hours.forEachIndexed { i, hour -> Text(hour, Modifier.align(places[i]), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall) }
            Hole(newest to dial.all.contentHashCode(), colors, Modifier.size(side * HOLE_SCALE))
            val today = DayDial.slot(now)
            Canvas(Modifier.size(side).then(gestures)) {
                val width = size.minDimension * 0.0125f
                for (i in 0 until DayDial.SLOTS) {
                    val turn = (i + 0.5f) / DayDial.SLOTS
                    val age = Math.floorMod(today - i, DayDial.SLOTS) / DayDial.SLOTS.toFloat()
                    val alpha = (1f - 0.45f * age) * focus.alpha(i, fade.value)
                    val reach = 1f - RAYS
                    val all = RAYS + reach * rays.length(i)
                    val part = RAYS + reach * rays.length(i + DayDial.SLOTS)
                    drawLine(colors.rest.copy(alpha = colors.rest.alpha * alpha), at(turn, part), at(turn, all.coerceAtLeast(RAYS + 0.004f)), width, StrokeCap.Round)
                    if (part > RAYS) drawLine(orange.copy(alpha = alpha), at(turn, RAYS), at(turn, part), width, StrokeCap.Round)
                }
                star(at((today + 0.5f) / DayDial.SLOTS, RAYS - 0.05f), size.minDimension * 0.021f, colors.hot)
                if (fall.value < 1f) infall(fall.value, (today + 0.5f) / DayDial.SLOTS, colors.hot)
            }
            Column(Modifier.size(side * HORIZON * 0.8f), Arrangement.Center, Alignment.CenterHorizontally) {
                // The horizon is black on every palette, so its words are white on every palette.
                val shown by animateIntAsState(count, tween(700, easing = EaseOutExpo), label = "count")
                val number = remember { NumberFormat.getIntegerInstance() }
                Text(number.format(shown), color = Color.White, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 1, autoSize = TextAutoSize.StepBased(14.sp, 36.sp))
                Text(picked ?: label, color = Color.White.copy(alpha = 0.76f), textAlign = TextAlign.Center, maxLines = 2, autoSize = TextAutoSize.StepBased(9.sp, 13.sp))
            }
        }
    }
}

/** A small still black hole for a card: [share] of what passed was swallowed, as an arc around it; null draws no arc. */
@Composable
internal fun HorizonGlyph(share: Float?, modifier: Modifier = Modifier) {
    val colors = horizonColors()
    val shown by animateFloatAsState(share ?: 0f, tween(700, easing = EaseOutExpo), label = "share")
    Box(modifier) {
        // Enlarged so that the disk reaches the arc, or the edge without one.
        val zoom = if (share == null) 1.4f else 1.2f
        Hole(share, colors, Modifier.fillMaxSize().scale(zoom))
        if (share != null) {
            Canvas(Modifier.matchParentSize()) {
                val stroke = Stroke(size.minDimension * 0.05f, cap = StrokeCap.Round)
                val edge = stroke.width / 2
                val arc = Size(size.width - stroke.width, size.height - stroke.width)
                drawArc(colors.rest, 0f, 360f, false, Offset(edge, edge), arc, style = stroke)
                if (shown > 0f) drawArc(colors.marked, -90f, 360f * shown, false, Offset(edge, edge), arc, style = stroke)
            }
        }
    }
}

/** The half hour under [touch] on a dial of [radius]; null inside the horizon. */
internal fun slotAt(touch: Offset, radius: Float): Int? {
    val from = touch - Offset(radius, radius)
    if (hypot(from.x, from.y) < radius * HORIZON) return null
    val turn = atan2(from.y, from.x) / (2 * PI) + 0.25
    return Math.floorMod(floor(turn * DayDial.SLOTS).toInt(), DayDial.SLOTS)
}

// From the start of the local half hour, which a zone such as UTC+05:45 does not share with UTC.
internal fun slotStart(slot: Int, now: Long, zone: TimeZone = TimeZone.getDefault()) = Date(now - Math.floorMod(now + zone.getOffset(now), 1_800_000L) + (slot - DayDial.slot(now, zone)) * 1_800_000L)

private fun slotLabel(slot: Int, now: Long, time: java.text.DateFormat) = "${time.format(slotStart(slot, now))}–${time.format(slotStart(slot + 1, now))}"

private fun DrawScope.star(at: Offset, arm: Float, color: Color) {
    val path = Path().apply {
        moveTo(at.x, at.y - arm)
        quadraticTo(at.x, at.y, at.x + arm, at.y)
        quadraticTo(at.x, at.y, at.x, at.y + arm)
        quadraticTo(at.x, at.y, at.x - arm, at.y)
        quadraticTo(at.x, at.y, at.x, at.y - arm)
        close()
    }
    drawPath(path, color)
}

// Five sparks leave the current half hour and spiral over the edge, each with its tail; the rim flashes as they cross.
private fun DrawScope.infall(progress: Float, turn: Float, color: Color) {
    val lead = progress * 1.5f
    val rim = HORIZON * HOLE_SCALE
    for (spark in 0 until 5) {
        for (tail in 0 until 9) {
            val p = (lead - spark * 0.1f - tail * 0.014f).takeIf { it in 0f..1f } ?: continue
            val distance = RAYS - (RAYS - rim) * p * p
            drawCircle(color.copy(alpha = (0.2f + 0.8f * p) * (1 - tail / 9f)), size.minDimension * (0.0065f - tail * 0.0005f), at(turn + (0.16f + spark * 0.05f) * p + 0.3f * p * p, distance))
        }
    }
    if (lead >= 1f) {
        val flash = (lead - 1f) * 2f
        drawCircle(color.copy(alpha = 0.7f * (1 - flash)), size.minDimension / 2 * rim * (1f + 0.22f * flash), style = Stroke(size.minDimension * 0.008f))
    }
}

private const val HOLE_SCALE = 0.94f

// Fractions of the dial's radius: the horizon, the disk's outer edge and where the rays start.
private const val HORIZON = 0.38f
private const val DISK = 0.7f
private const val RAYS = 0.74f
private const val TURN = 150f
private const val TURNING = 7000
private const val FALL = 1100

/** Test tag of the dial. */
const val EVENT_HORIZON = "event_horizon"
