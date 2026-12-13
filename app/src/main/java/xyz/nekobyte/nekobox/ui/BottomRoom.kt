package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.text.format.Formatter
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.google.android.material.elevation.ElevationOverlayProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.localTitle
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.resolveStyle
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.compose.GlassExport
import xyz.nekobyte.nekobox.ui.compose.GlassHost
import xyz.nekobyte.nekobox.ui.compose.glassBand
import xyz.nekobyte.nekobox.ui.compose.glassPane
import xyz.nekobyte.nekobox.ui.compose.rememberGlassExport
import xyz.nekobyte.nekobox.widget.OrbView
import xyz.nekobyte.nekobox.widget.glass.Glass
import kotlin.math.atan
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The main window's bottom room: the connect button and, under it, the stats bar (speeds and the connection's status; a
 * tap checks the connection), above the navigation bar. Connected, the bar slides away while the screen scrolls
 * ([onScroll], while [statsAllowed]); the button rides in its cradle and rests above the navigation bar while the bar is
 * away. Where they are is told to the window ([onPlaced]) for the Apply bar and the messages.
 */
class BottomRoomState(private val activity: MainActivity) {
    var state by mutableStateOf(BaseService.State.Idle)
        private set

    // The activity's context is attached after the room is constructed.
    internal val orbScroll by lazy { OrbScroll(activity) }
    val orbShown get() = statsAllowed && !orbScroll.hidden

    /** Whether the destination shows the dock. A scroll can hide it but can never override that choice. */
    var statsAllowed by mutableStateOf(true)

    /** Whether the stats bar is slid away, or on its way. */
    var statsHidden by mutableStateOf(false)
        private set

    val hideOnScroll get() = state == BaseService.State.Connected

    internal var tx by mutableStateOf("")
        private set
    internal var rx by mutableStateOf("")
        private set
    internal var txDescription by mutableStateOf("")
        private set
    internal var rxDescription by mutableStateOf("")
        private set
    internal var status by mutableStateOf(AnnotatedString(""))
        private set
    private var testing = false

    // As placed, in the window: the stats bar's top and how far it is slid away, the connect button's top and whether
    // it shows.
    var statsTop = Float.POSITIVE_INFINITY
        private set
    var statsSlide = 0f
        private set
    var orbTop = Float.POSITIVE_INFINITY
        private set

    /** How far the button is down from where it stands with the bar shown: the bar's slide, up to its resting place. */
    var orbSlide = 0f
        private set
    var orbVisible = true
        private set

    /** Called whenever the button or the bar moves. */
    var onPlaced: () -> Unit = {}

    internal var orb: OrbView? = null

    fun showStats() {
        statsHidden = false
    }

    fun hideStats() {
        statsHidden = true
    }

    /** A scroll of [dy] beneath the room, in Compose's sign (below 0 towards the end): away, or back. */
    fun onScroll(dy: Float) {
        if (!hideOnScroll || !statsAllowed) return
        if (dy < 0) {
            hideStats()
        } else if (dy > 0) {
            showStats()
        }
    }

    fun changeState(state: BaseService.State, animate: Boolean, failure: String?) {
        this.state = state
        orbScroll.reset()
        orb?.showing = orbShown
        orb?.show(state, animate, failure)
        fun whenStarted(what: () -> Unit) = activity.lifecycleScope.launch {
            delay(100L)
            activity.withStarted { what() }
        }
        if (state == BaseService.State.Connected) {
            whenStarted {
                if (statsAllowed) showStats()
                // "Connected," in green; the "tap to check connection" hint in detail color.
                status = if (DnsSettings.local) {
                    oneTone(DnsSettings.mode.localTitle(), R.attr.statusConnectedColor)
                } else {
                    twoTone(activity.getText(R.string.vpn_connected), ',', R.attr.statusConnectedColor, R.attr.statusDetailColor)
                }
            }
        } else {
            whenStarted { hideStats() }
            updateSpeed(0, 0)
            // Stopped and stopping in red ("Shutting down…" reads as red), connecting in its color, others in the bar's
            // text color.
            val attr = when (state) {
                BaseService.State.Stopped, BaseService.State.Stopping -> R.attr.statusStoppedColor
                BaseService.State.Connecting -> R.attr.statusConnectingColor
                else -> if (Glass.enabled) android.R.attr.textColorPrimary else com.google.android.material.R.attr.colorOnPrimary
            }
            val text = activity.getText(
                when (state) {
                    BaseService.State.Connecting -> R.string.connecting
                    BaseService.State.Stopping -> R.string.stopping
                    else -> R.string.not_connected
                },
            )
            status = oneTone(text, attr)
        }
    }

    // The arrows are for the eye; a screen reader says what each number is.
    fun updateSpeed(txRate: Long, rxRate: Long) {
        val up = activity.getString(R.string.speed, Formatter.formatFileSize(activity, txRate))
        val down = activity.getString(R.string.speed, Formatter.formatFileSize(activity, rxRate))
        tx = "▲  $up"
        txDescription = activity.getString(R.string.speed_upload, up)
        rx = "▼  $down"
        rxDescription = activity.getString(R.string.speed_download, down)
    }

    /** Checks the connection, once at a time, and shows the result as the status. */
    fun testConnection() {
        if (testing) return
        testing = true
        status = oneTone(activity.getText(R.string.connection_test_testing), R.attr.statusTestingColor)
        runOnDefaultDispatcher {
            try {
                val elapsed = activity.urlTest()
                onMainDispatcher {
                    testing = false
                    val text = activity.getString(if (DataStore.connectionTestURL.startsWith("https://")) R.string.connection_test_available else R.string.connection_test_available_http, elapsed)
                    // "Success:" in green; the handshake detail in detail color.
                    status = twoTone(text, ':', R.attr.statusConnectedColor, R.attr.statusDetailColor)
                }
            } catch (e: Exception) {
                Logs.w(e.toString())
                onMainDispatcher {
                    testing = false
                    status = oneTone(activity.getText(R.string.connection_test_testing), R.attr.statusTestingColor)
                    activity.snackbar(activity.getString(R.string.connection_test_error, e.readableMessage)).show()
                }
            }
        }
    }

    internal fun placed(statsTop: Float, statsSlide: Float, orbTop: Float, orbSlide: Float, orbVisible: Boolean) {
        if (statsTop == this.statsTop && statsSlide == this.statsSlide && orbTop == this.orbTop && orbSlide == this.orbSlide && orbVisible == this.orbVisible) return
        this.statsTop = statsTop
        this.statsSlide = statsSlide
        this.orbTop = orbTop
        this.orbSlide = orbSlide
        this.orbVisible = orbVisible
        onPlaced()
    }

    private fun color(attr: Int) = Color(activity.getColorAttr(attr))

    private fun oneTone(text: CharSequence, attr: Int) = AnnotatedString(text.toString(), SpanStyle(color(attr)))

    // The lead, up to and with [separator], in one color, the rest in another: "Connected," and "Success:".
    private fun twoTone(text: CharSequence, separator: Char, lead: Int, rest: Int): AnnotatedString {
        val words = text.toString()
        val cut = words.indexOf(separator) + 1
        if (cut == 0) return oneTone(words, lead)
        return buildAnnotatedString {
            withStyle(SpanStyle(color(lead))) { append(words, 0, cut) }
            withStyle(SpanStyle(color(rest))) { append(words, cut, words.length) }
        }
    }
}

/**
 * The connect button over the stats bar. With [glass] the bar is a capsule of glass over a band where the screen fades
 * out, and the button a glass orb that shows the capsule too; otherwise the bar is filled, the button in its cradle.
 */
@Composable
internal fun BottomRoom(room: BottomRoomState, glass: GlassHost?, onConnect: () -> Unit, modifier: Modifier = Modifier) {
    val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var barHeight by remember { mutableIntStateOf(0) }
    val slide by animateFloatAsState(
        if (room.statsHidden) barHeight.toFloat() else 0f,
        // As the View bar slid: back over 500 ms, away over 400 ms, emphasized.
        tween(if (room.statsHidden) 400 else 500, easing = EMPHASIZED),
        label = "stats",
    )
    val orbScale by animateFloatAsState(if (room.orbShown) 1f else 0f, tween(if (room.orbShown) 200 else 150), label = "orb")
    // Slid away whole, the bar is not drawn, and the button does not show it: off screen, its glass would still be
    // rendered on every frame that moves the frost.
    val statsAway by remember { derivedStateOf { slide >= barHeight } }
    val export = if (glass?.live == true) rememberGlassExport() else null
    Layout(
        {
            StatsBar(room, glass, export, nav, cradle = orbScale, Modifier.onSizeChanged { barHeight = it.height }.drawWithContent { if (!statsAway) drawContent() })
            Orb(room, glass, export.takeUnless { statsAway }, orbScale, onConnect)
        },
        modifier.fillMaxWidth(),
    ) { (bar, orb), constraints ->
        val rise = RISE.toPx()
        val barPlaced = bar.measure(constraints.copy(minHeight = 0))
        val size = ORB_SIZE.roundToPx()
        val orbPlaced = orb.measure(Constraints.fixed(size, size))
        val height = barPlaced.height + rise.roundToInt()
        layout(constraints.maxWidth, height) {
            val rest = height - (nav + ORB_REST).toPx() - size
            val orbAt = min(slide, rest)
            barPlaced.place(0, (rise + slide).roundToInt())
            orbPlaced.place((constraints.maxWidth - size) / 2, orbAt.roundToInt())
            // Told where they are as placed, in the frame that shows them there.
            val top = coordinates?.positionInRoot()?.y ?: return@layout
            val orbVisible = orbScale > 0f
            val away = slide >= barPlaced.height
            glass?.frost?.bottomFrom = when {
                orbVisible -> top + min(orbAt, rise + slide)
                away -> Float.POSITIVE_INFINITY
                else -> top + rise + slide
            }
            room.placed(top + rise + slide, slide, top + orbAt, orbAt - min(0f, rest), orbVisible)
        }
    }
}

/**
 * The highest top of the docks shown in full, from the window's [bottom]: the stats bar back by its slide and the button
 * by its own, which stops at its resting place. A dock not on show has an infinite top.
 */
internal fun shownDockTop(bottom: Float, statsTop: Float, statsSlide: Float, orbTop: Float, orbSlide: Float): Float {
    var top = bottom
    if (statsTop.isFinite()) top = min(top, statsTop - statsSlide)
    if (orbTop.isFinite()) top = min(top, orbTop - orbSlide)
    return top
}

@Composable
private fun StatsBar(room: BottomRoomState, glass: GlassHost?, export: GlassExport?, nav: Dp, cradle: Float, modifier: Modifier) {
    val connected = room.state == BaseService.State.Connected && !DnsSettings.local
    val inset = CAPSULE_INSET
    val check = stringResource(R.string.connection_check)
    val interaction = remember { MutableInteractionSource() }
    // The whole bar takes the touch, as the View bar did: connected, a tap checks the connection; otherwise it does nothing.
    val tap = if (connected) Modifier.clickable(interaction, indication = null, onClickLabel = check) { room.testConnection() } else Modifier
    Tooltip(room.status.text, modifier) {
        StatsBarContent(room, glass, export, nav, cradle, inset, Modifier.fillMaxWidth().then(tap).testTag(STATS))
    }
}

@Composable
private fun StatsBarContent(room: BottomRoomState, glass: GlassHost?, export: GlassExport?, nav: Dp, cradle: Float, inset: Dp, modifier: Modifier) {
    val context = LocalContext.current
    Box(modifier) {
        if (glass != null) {
            var height by remember { mutableIntStateOf(0) }
            val solid = with(LocalDensity.current) { height.toDp() } - inset
            // The screen fades out under the capsule, so its status reads over anything.
            Box(Modifier.matchParentSize().onSizeChanged { height = it.height }.glassBand(glass, solid = solid, bottom = true))
            Box(Modifier.matchParentSize().padding(start = inset, top = inset, end = inset, bottom = nav + inset).glassPane(glass, RoundedCornerShape(inset * 2), export = export) { 0f })
        } else {
            val fill = remember(context) { Color(context.statsBarColor()) }
            Box(Modifier.matchParentSize().background(fill, CradleShape(cradle)))
        }
        // With glass the words keep clear of the capsule's round ends.
        val side = BAR_PADDING + if (glass != null) inset * 2 else 0.dp
        Column(Modifier.padding(bottom = nav).heightIn(min = BAR_HEIGHT).padding(start = side, end = side, top = 16.dp, bottom = 16.dp)) {
            val speed = remember(context) { Color(context.getColorAttr(R.attr.speedTextColor)) }
            val line = TextStyle(fontSize = 14.sp, color = speed, platformStyle = PlatformTextStyle(includeFontPadding = true))
            Text(room.tx, Modifier.semantics { contentDescription = room.txDescription }, style = line, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(room.rx, Modifier.semantics { contentDescription = room.rxDescription }, style = line, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // A new status, such as a test result, fades in; the words are right from the first frame.
            val fade = remember { Animatable(1f) }
            val words = room.status.text
            var shownWords by remember { mutableStateOf(words) }
            LaunchedEffect(words) {
                if (words == shownWords) return@LaunchedEffect
                shownWords = words
                fade.snapTo(STATUS_FROM)
                fade.animateTo(1f, tween(STATUS_FADE, easing = EASE_OUT))
            }
            Text(
                room.status,
                Modifier.graphicsLayer { alpha = fade.value }.semantics { liveRegion = LiveRegionMode.Polite },
                style = TextStyle(fontSize = 16.sp, platformStyle = PlatformTextStyle(includeFontPadding = true)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Orb(room: BottomRoomState, glass: GlassHost?, over: GlassExport?, scale: Float, onConnect: () -> Unit) {
    val context = LocalContext.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    // In: a quick swell that overshoots like a drop; out: an easy settle, as the glass buttons press.
    val press by animateFloatAsState(
        if (pressed) 1f else 0f,
        if (pressed) tween(240, easing = { OVERSHOOT.getInterpolation(it) }) else tween(360, easing = { DECELERATE.getInterpolation(it) }),
        label = "press",
    )
    val state = room.state
    val enabled = state.canStop || state == BaseService.State.Stopped
    val description = stringResource(if (state.canStop) R.string.stop else R.string.connect)
    // Hidden, it keeps its place but takes no action and no focus: nothing reaches a button that is not there.
    val shown = room.orbShown
    val plate = if (glass != null) {
        Modifier.glassPane(glass, CircleShape, over = over) { press }
    } else {
        // A raised button, higher while pressed, as the View button was.
        val fill = remember(context) { Color(context.getColorAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh)) }
        Modifier.shadow(6.dp + 6.dp * press.coerceIn(0f, 1f), CircleShape).background(fill, CircleShape)
    }
    val action = if (shown) {
        Modifier
            .clickable(interaction, ripple(bounded = false, radius = ORB_SIZE / 2), enabled = enabled, role = Role.Button, onClick = onConnect)
            .pointerHoverIcon(if (enabled) PointerIcon.Hand else PointerIcon.Default)
            .semantics { contentDescription = description }
    } else {
        Modifier.clearAndSetSemantics {}
    }
    Tooltip(description, enabled = shown) {
        Box(Modifier.fillMaxSize()) {
            // Only the artwork shrinks to zero. A zero-scale layer can't map touches back to the button.
            Box(
                Modifier.matchParentSize()
                    .drawWithContent { if (scale > 0f) drawContent() }
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        alpha = scale
                    }
                    .then(plate)
                    .clip(CircleShape),
            ) {
                AndroidView(
                    { OrbView(it).also { orb -> orb.show(room.state, false) }.also { room.orb = it } },
                    Modifier.matchParentSize(),
                    update = { it.showing = room.orbShown },
                    onRelease = { if (room.orb === it) room.orb = null },
                )
            }
            // The full 72 dp target sits above AndroidView, outside the drawing layers and their clips.
            Box(Modifier.matchParentSize().testTag(ORB).then(action))
        }
    }
}

/** [content] with [text] as its tooltip, shown on a long press or a mouse hover, as the View widgets' tooltips were. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Tooltip(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable () -> Unit) = TooltipBox(
    TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
    { PlainTooltip { Text(text) } },
    rememberTooltipState(),
    modifier,
    enableUserInput = enabled && text.isNotEmpty(),
    content = content,
)

/**
 * The stats bar's fill with the button's cradle cut into its top edge, as Material's BottomAppBar draws it for a round
 * button (BottomAppBarTopEdgeTreatment): [depth] 1 cuts it whole, 0 leaves the edge straight, as the button shrinks away.
 */
private class CradleShape(private val depth: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path()
        with(density) {
            val radius = (ORB_SIZE.toPx() + 2 * CRADLE_MARGIN.toPx()) / 2
            val corner = depth * CRADLE_CORNER.toPx()
            val middle = size.width / 2
            // The cradle's middle sits above the edge as far as the button's does, and sinks to a straight edge with it.
            val offset = depth * CRADLE_OFFSET.toPx() + (1 - depth) * radius
            path.moveTo(0f, 0f)
            if (offset < radius) {
                val between = radius + corner
                val dy = offset + corner
                val dx = sqrt(between * between - dy * dy)
                val cornerArc = Math.toDegrees(atan(dx / dy).toDouble()).toFloat()
                val cutoutArc = 90 - cornerArc
                path.lineTo(middle - dx, 0f)
                path.arcTo(Rect(middle - dx - corner, 0f, middle - dx + corner, 2 * corner), 270f, cornerArc, false)
                path.arcTo(Rect(middle - radius, -radius - offset, middle + radius, radius - offset), 180 - cutoutArc, cutoutArc * 2 - 180, false)
                path.arcTo(Rect(middle + dx - corner, 0f, middle + dx + corner, 2 * corner), 270 - cornerArc, cornerArc, false)
            }
            path.lineTo(size.width, 0f)
            path.lineTo(size.width, size.height)
            path.lineTo(0f, size.height)
            path.close()
        }
        return Outline.Generic(path)
    }

    override fun equals(other: Any?) = other is CradleShape && other.depth == depth

    override fun hashCode() = depth.hashCode()
}

/** The View stats bar's fill: its style's tint, with the elevation overlay dark themes put on surfaces. */
private fun Context.statsBarColor(): Int {
    val tint = com.google.android.material.R.attr.backgroundTint
    val elevation = com.google.android.material.R.attr.elevation
    val attrs = intArrayOf(tint, elevation).sortedArray()
    val values = obtainStyledAttributes(resolveStyle(R.attr.bottomAppBarStyle), attrs)
    try {
        val color = values.getColor(attrs.indexOf(tint), 0)
        return ElevationOverlayProvider(this).compositeOverlayIfNeeded(color, values.getDimension(attrs.indexOf(elevation), 0f))
    } finally {
        values.recycle()
    }
}

private val ORB_SIZE = 72.dp

// The button rises above the bar's top edge by this much: its middle sits 12 dp above it, as in the View bar's cradle.
private val RISE = ORB_SIZE / 2 + 12.dp

// With the bar away, the button rests this far above the navigation bar.
private val ORB_REST = 16.dp
private val CRADLE_MARGIN = 6.dp
private val CRADLE_CORNER = 4.dp
private val CRADLE_OFFSET = 12.dp
private val CAPSULE_INSET = 12.dp
private val BAR_PADDING = 20.dp
private val BAR_HEIGHT = 80.dp
private val EMPHASIZED = CubicBezierEasing(0.2f, 0f, 0f, 1f)
private val EASE_OUT = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
private const val STATUS_FROM = 0.25f
private const val STATUS_FADE = 180
private val OVERSHOOT = OvershootInterpolator(2.5f)
private val DECELERATE = DecelerateInterpolator(1.5f)

/** Test tags of the connect button and the stats bar. */
const val ORB = "orb"
const val STATS = "stats"
