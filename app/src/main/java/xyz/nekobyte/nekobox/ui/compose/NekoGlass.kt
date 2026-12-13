package xyz.nekobyte.nekobox.ui.compose

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.effects.lens
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.widget.glass.Glass
import kotlin.math.ceil

/**
 * Liquid glass for a Compose screen: panes float over the content and refract it at their rims, and the content fades
 * into the canvas beneath the top bar. The screen's content is recorded only on Android 13+ with liquid glass on
 * ([live]); older versions draw the panes as a flat tint. Screens use this file only: the library behind it can change
 * without them.
 */
@Stable
class GlassHost internal constructor(
    /** The screen's content as frosted for the band and the panes; null while glass is flat. */
    internal val frost: GlassFrost?,
    internal val canvas: Color,
    internal val tint: Color,
    internal val blur: Dp,
    internal val bezel: Dp,
    internal val refraction: Dp,
    /** Which content records the frost through this host ([glassContent]); null for a host of one screen. */
    internal val source: Any? = null,
    /** The band whose layer draws the frost of this host's panes ([glassBand]); null where each pane draws its own. */
    internal val band: GlassBandPanes? = null,
) {
    val live get() = frost != null
    internal val dark = canvas.luminance() < 0.5f

    /** This host as [source]'s content uses it: it records the frost only while the frost's [GlassFrost.recorder] is [source]. */
    fun recordedBy(source: Any) = GlassHost(frost, canvas, tint, blur, bezel, refraction, source, band)

    /** This host for the panes of one [glassBand], which lie inside it: the band draws their frost in its own layer. */
    internal fun withBandPanes() = GlassHost(frost, canvas, tint, blur, bezel, refraction, source, GlassBandPanes())
}

/**
 * The main window's glass, made by its shell: the screen on show records the frost, and its bars, the connect button,
 * the stats bar and the drawer show it. Null elsewhere, where a screen makes its own (rememberGlassHost).
 */
val LocalGlassHost = staticCompositionLocalOf<GlassHost?> { null }

/**
 * The content behind the glass, recorded once a frame and shown from that recording, and the parts of it the glass
 * reaches frosted once for all of it: drawn at a quarter of its size and blurred there (a sixteenth of the pixels), then
 * drawn back at full size. Blurring each pane at full size cost the render thread more than the screen itself. Without blur the copy stays at full size, so the panes refract the content sharp. The
 * parts: the strip under the top band, the bottom from [bottomFrom] (the connect button and the stats bar), and the
 * whole content while [whole] (the drawer out; the content is still then, so the copy is not made again). [margin] is
 * how far past a part the blur and the bend reach.
 */
@Stable
internal class GlassFrost(private val content: GraphicsLayer, internal val frost: GraphicsLayer, private val canvas: Color, private val blur: Float, private val margin: Float) : Backdrop {
    internal val resolution = if (blur > 0f) FROST else 1f

    /** The content that records the frost now (a [GlassHost.source]); null lets every content record. */
    var recorder: () -> Any? = { null }

    /** Whether the glass reaches over the whole content, as the drawer does while it is out. */
    var whole: () -> Boolean = { false }

    /** The window y from which the glass at the bottom reaches down; infinite while none shows there. */
    var bottomFrom by mutableFloatStateOf(Float.POSITIVE_INFINITY)

    /** Where the content lies in the window, for the glass to find its part of the frost. */
    var origin: Offset? by mutableStateOf(null)

    override val isCoordinatesDependent = true

    // What one recording draws, kept here so a frame allocates nothing: the content's draw.
    private var drawing: ContentDrawScope? = null
    private var top = 0f
    private var bottom = 0f
    private val recordContent: DrawScope.() -> Unit = { drawing?.drawContent() }
    private val recordFrost: DrawScope.() -> Unit = {
        scale(resolution, resolution, Offset.Zero) {
            // In the content's own size here: the copy is drawn at [resolution] of it.
            val width = size.width / resolution
            val height = size.height / resolution
            copyPart(0f, top, width)
            if (bottom < height) copyPart(bottom, height, width)
        }
    }

    private fun DrawScope.copyPart(from: Float, to: Float, width: Float) {
        if (to <= from) return
        clipRect(0f, from, width, to) {
            // The canvas under the content, so the glass hides what it covers instead of showing it sharp.
            drawRect(canvas, Offset(0f, from), Size(width, to - from))
            drawLayer(content)
        }
    }

    /** Draws the content through its recording and frosts what the glass reaches; [reach] is the bottom of the top band. */
    fun ContentDrawScope.drawAndFrost(source: Any?, reach: Float) {
        drawing = this
        content.record(block = recordContent)
        drawing = null
        drawLayer(content)
        onRecord?.invoke(source)
        val height = size.height
        val whole = whole()
        top = if (whole) height else frostTop(height, reach + margin)
        // Not observed: a screen that only moves (scaling in) is not recorded again for it. It starts lower while it
        // comes in, so the bottom part is taken from higher up then, never less than the glass needs.
        val originY = Snapshot.withoutReadObservation { origin?.y } ?: 0f
        bottom = if (whole) height else frostBottom(height, top, bottomFrom - originY - margin)
        val width = ceil(size.width * resolution).toInt()
        val copyHeight = ceil((if (bottom < height) height else top) * resolution).toInt()
        if (width <= 0 || copyHeight <= 0) return
        if (blur > 0f && frost.renderEffect == null) frost.renderEffect = BlurEffect(blur * resolution, blur * resolution, TileMode.Clamp)
        frost.record(IntSize(width, copyHeight), recordFrost)
    }

    override fun DrawScope.drawBackdrop(density: Density, coordinates: LayoutCoordinates?, layerBlock: (GraphicsLayerScope.() -> Unit)?) {
        val glass = coordinates?.takeIf { it.isAttached } ?: return
        val content = origin ?: return
        // In the window: the glass of the shell and the content it shows are in compositions of their own.
        val offset = glass.positionInWindow() - content
        translate(-offset.x, -offset.y) { scale(1 / resolution, 1 / resolution, Offset.Zero) { drawLayer(frost) } }
    }

    internal companion object {
        /** Told of every recording, with its source; set by tests only. */
        @Volatile
        var onRecord: ((Any?) -> Unit)? = null
    }
}

/** Where the frost's top part ends in content [height]: at [top], the band's reach, within the content. */
internal fun frostTop(height: Float, top: Float) = top.coerceIn(0f, height)

/** Where the frost's bottom part starts: at [bottom] (infinite for none), not above the top part's end [top]. */
internal fun frostBottom(height: Float, top: Float, bottom: Float) = if (bottom.isFinite()) bottom.coerceIn(top, height) else height

/**
 * What a pane drew, for the glass over it ([GlassHost] panes given it as their backdrop): the stats bar for the connect
 * button. Never content the pane itself shows, so no glass draws itself.
 */
@Stable
class GlassExport internal constructor(internal val layer: LayerBackdrop) : Backdrop {
    internal var coordinates: LayoutCoordinates? by mutableStateOf(null, neverEqualPolicy())

    override val isCoordinatesDependent = true

    override fun DrawScope.drawBackdrop(density: Density, coordinates: LayoutCoordinates?, layerBlock: (GraphicsLayerScope.() -> Unit)?) {
        val glass = coordinates?.takeIf { it.isAttached } ?: return
        val pane = this@GlassExport.coordinates?.takeIf { it.isAttached } ?: return
        val offset = glass.positionInWindow() - pane.positionInWindow()
        translate(-offset.x, -offset.y) { drawLayer(layer.graphicsLayer) }
    }
}

@Composable
fun rememberGlassExport(): GlassExport {
    val layer = rememberLayerBackdrop()
    return remember(layer) { GlassExport(layer) }
}

/**
 * Liquid glass for this screen, or null while the setting is off. Settings changes recreate the activity. [live] false
 * draws the panes flat, as on Android 12 and older: nothing is recorded.
 */
@Composable
fun rememberGlassHost(live: Boolean = true): GlassHost? {
    if (!Glass.enabled) return null
    val context = LocalContext.current
    val canvas = remember(context) { Color(Glass.canvasColor(context)) }
    val bezel = dimensionResource(R.dimen.glass_bezel)
    val refraction = dimensionResource(R.dimen.glass_refraction)
    val frost = if (live && Build.VERSION.SDK_INT >= 33) {
        val content = rememberGraphicsLayer()
        val strip = rememberGraphicsLayer()
        val density = LocalDensity.current
        remember(content, strip, canvas, density) {
            val blur = with(density) { Glass.blurDp.dp.toPx() }
            GlassFrost(content, strip, canvas, blur, margin = blur + with(density) { refraction.toPx() })
        }
    } else {
        null
    }
    return remember(context, frost) { GlassHost(frost, canvas, Color(Glass.tint(context)), Glass.blurDp.dp, bezel, refraction) }
}

/**
 * The content the panes show, beneath them, frosted down to [reach] from its top, where the band and the panes end. One
 * records at a time, the host's source while it is the frost's recorder (the screen on show); the others, such as a
 * screen on its way out, draw as they are. The panes must not sit inside it.
 */
fun Modifier.glassContent(host: GlassHost?, reach: Dp): Modifier {
    val frost = host?.frost ?: return this
    return onGloballyPositioned { if (frost.recorder() == host.source) frost.origin = it.positionInWindow() }.drawWithContent {
        if (frost.recorder() == host.source) with(frost) { drawAndFrost(host.source, reach.toPx()) } else drawContent()
    }
}

/**
 * The scroll edge band below the top bar: the content passing under it frosts (live) and fades into the canvas, so
 * the bar's text reads over anything. Solid down to [solid], then fading out over the rest of the height. Live, the
 * band is one layer that also draws the frost of the panes inside it whose host is [host] ([GlassHost.withBandPanes]).
 */
fun Modifier.glassBand(host: GlassHost, solid: Dp, bottom: Boolean = false): Modifier {
    // From the band's screen edge: the top for a top band, the bottom for one at the bottom ([bottom]).
    fun gradient(vararg stops: Pair<Float, Color>) = if (bottom) Brush.verticalGradient(*stops.map { (at, color) -> 1f - at to color }.reversed().toTypedArray()) else Brush.verticalGradient(*stops)
    val frost = host.frost
    if (frost == null || Build.VERSION.SDK_INT < 33) {
        return drawBehind {
            val end = solid.toPx() / size.height
            drawRect(gradient(0f to host.canvas.copy(alpha = SHARP_BAND_EDGE), end to host.canvas.copy(alpha = SHARP_BAND_SOLID), 1f to Color.Transparent))
        }
    }
    // The canvas over the frosted content: denser at the screen edge, denser still without blur.
    val (edge, inner) = if (host.blur > 0.dp) LIVE_BAND_EDGE to LIVE_BAND_SOLID else SHARP_BAND_EDGE to SHARP_BAND_SOLID
    val tint: DrawScope.(Float) -> Unit = { solidPx ->
        val end = solidPx / size.height
        drawRect(gradient(0f to host.canvas.copy(alpha = edge), end to host.canvas.copy(alpha = inner), 1f to host.canvas.copy(alpha = inner)))
    }
    return this then GlassBandElement(frost, host.band, tint, solid, bottom, host.bezel, host.refraction)
}

/**
 * The panes of one band ([GlassHost.withBandPanes]): the band's layer draws their frost, bent at their rims, so the bar's
 * buttons and the tabs under it cost one layer with the band instead of two each.
 */
internal class GlassBandPanes {
    val panes = mutableListOf<GlassPaneNode>()
    var band: DrawModifierNode? = null

    fun changed() {
        band?.takeIf { it.node.isAttached }?.invalidateDraw()
    }
}

@RequiresApi(33)
private data class GlassBandElement(
    val frost: GlassFrost,
    val panes: GlassBandPanes?,
    // The canvas over the frost, drawn as paint, not by the shader: the system's dark override for light themes
    // ("Make more apps dark") recolors paint but not a shader's own colors.
    val tint: DrawScope.(solid: Float) -> Unit,
    val solid: Dp,
    val bottom: Boolean,
    val bezel: Dp,
    val refraction: Dp,
) : ModifierNodeElement<GlassBandNode>() {
    override fun create() = GlassBandNode(this)

    override fun update(node: GlassBandNode) = node.update(this)
}

/**
 * Draws the band and its panes' frost through one offscreen layer and [GLASS_BAND_SHADER]: the layer holds the frost,
 * and the canvas over it outside the panes; the shader fades that out (what an offscreen layer masked with a gradient
 * drew before) and, within each pane, bends the frost at its rim. The panes draw their tint, what they hold and their
 * rim themselves, over it.
 */
@RequiresApi(33)
private class GlassBandNode(private var band: GlassBandElement) :
    Modifier.Node(),
    DrawModifierNode,
    GlobalPositionAwareModifierNode {
    private var coordinates: LayoutCoordinates? = null
    private var layer: GraphicsLayer? = null
    private val shader = RuntimeShader(GLASS_BAND_SHADER)
    private val boxes = FloatArray(4 * MAX_BAND_PANES)
    private val radii = FloatArray(4 * MAX_BAND_PANES)
    private val lenses = FloatArray(2 * MAX_BAND_PANES)

    // The panes' outlines as swelled, which the canvas stays out of.
    private val outlines = Path()

    // Everything the shader's uniforms were last set from: a frame that changes none of it keeps the layer's effect.
    private val uniforms = FloatArray(UNIFORMS)
    private val lastUniforms = FloatArray(UNIFORMS)

    fun update(band: GlassBandElement) {
        if (band.panes != this.band.panes) {
            this.band.panes?.let { if (it.band === this) it.band = null }
            band.panes?.band = this
        }
        this.band = band
        invalidateDraw()
    }

    override fun onAttach() {
        layer = requireGraphicsContext().createGraphicsLayer()
        band.panes?.band = this
    }

    override fun onDetach() {
        layer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        layer = null
        coordinates = null
        band.panes?.let { if (it.band === this) it.band = null }
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        val layer = layer
        val at = coordinates?.takeIf { it.isAttached }
        if (layer != null && at != null && size.width >= 1f && size.height >= 1f) {
            val count = placePanes(at)
            val solid = band.solid.toPx()
            floatArrayOf(size.width, size.height, solid, if (band.bottom) 1f else 0f, count.toFloat()).copyInto(uniforms)
            boxes.copyInto(uniforms, PANES_AT)
            radii.copyInto(uniforms, PANES_AT + boxes.size)
            lenses.copyInto(uniforms, PANES_AT + boxes.size + radii.size)
            if (layer.renderEffect == null || !uniforms.contentEquals(lastUniforms)) {
                uniforms.copyInto(lastUniforms)
                shader.setFloatUniform("size", size.width, size.height)
                shader.setFloatUniform("solid", solid)
                shader.setFloatUniform("fromBottom", if (band.bottom) 1f else 0f)
                shader.setIntUniform("paneCount", count)
                shader.setFloatUniform("paneBox", boxes)
                shader.setFloatUniform("paneRadii", radii)
                shader.setFloatUniform("paneLens", lenses)
                layer.renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
            }
            layer.record {
                with(band.frost) { drawBackdrop(this@record, at, null) }
                clipPath(outlines, ClipOp.Difference) { band.tint(this, solid) }
            }
            drawLayer(layer)
        }
        drawContent()
    }

    /** Puts the panes' boxes, corners and lens, as each has swelled, in the uniforms' arrays; returns how many there are. */
    private fun DrawScope.placePanes(at: LayoutCoordinates): Int {
        outlines.rewind()
        var count = 0
        for (pane in band.panes?.panes.orEmpty()) {
            // shortcut: panes past MAX_BAND_PANES show the band under their tint, unbent; raise it if a bar ever holds more.
            if (count == MAX_BAND_PANES) break
            val paneAt = pane.coordinates?.takeIf { it.isAttached } ?: continue
            val box = at.localBoundingBoxOf(paneAt, clipBounds = false)
            val corners = when (val outline = pane.shape.createOutline(box.size, layoutDirection, this)) {
                is Outline.Rounded -> outline.roundRect.run { floatArrayOf(topLeftCornerRadius.x, topRightCornerRadius.x, bottomRightCornerRadius.x, bottomLeftCornerRadius.x) }
                is Outline.Rectangle -> floatArrayOf(0f, 0f, 0f, 0f)
                is Outline.Generic -> throw UnsupportedOperationException("A glass pane in a band is a rounded rectangle")
            }
            // Swelled about its middle, as its own layer scales what it holds.
            val swell = 1f + SWELL * pane.press()
            boxes[4 * count] = box.center.x
            boxes[4 * count + 1] = box.center.y
            boxes[4 * count + 2] = box.width / 2 * swell
            boxes[4 * count + 3] = box.height / 2 * swell
            for (corner in 0..3) radii[4 * count + corner] = corners[corner] * swell
            lenses[2 * count] = band.bezel.toPx() * swell
            lenses[2 * count + 1] = -band.refraction.toPx() * swell
            val grown = Rect(box.center.x - boxes[4 * count + 2], box.center.y - boxes[4 * count + 3], box.center.x + boxes[4 * count + 2], box.center.y + boxes[4 * count + 3])
            outlines.addRoundRect(
                RoundRect(
                    grown,
                    CornerRadius(radii[4 * count]),
                    CornerRadius(radii[4 * count + 1]),
                    CornerRadius(radii[4 * count + 2]),
                    CornerRadius(radii[4 * count + 3]),
                ),
            )
            count++
        }
        return count
    }
}

private data class GlassPaneElement(val panes: GlassBandPanes, val shape: Shape, val press: () -> Float) : ModifierNodeElement<GlassPaneNode>() {
    override fun create() = GlassPaneNode(panes, shape, press)

    override fun update(node: GlassPaneNode) = node.update(panes, shape, press)
}

/** A pane whose frost its band draws: tells the band where it is, its [shape] and how far it is pressed. */
internal class GlassPaneNode(private var panes: GlassBandPanes, var shape: Shape, var press: () -> Float) :
    Modifier.Node(),
    GlobalPositionAwareModifierNode {
    var coordinates: LayoutCoordinates? = null
        private set

    fun update(panes: GlassBandPanes, shape: Shape, press: () -> Float) {
        if (panes != this.panes && isAttached) {
            this.panes.panes -= this
            this.panes.changed()
            panes.panes += this
        }
        this.panes = panes
        this.shape = shape
        this.press = press
        panes.changed()
    }

    override fun onAttach() {
        panes.panes += this
        panes.changed()
    }

    override fun onDetach() {
        panes.panes -= this
        coordinates = null
        panes.changed()
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        panes.changed()
    }
}

/**
 * A pane of glass in [shape]: frosted and bent at its rim (live) under the theme's glass tint, with a hairline rim,
 * and on light canvases a soft edge that sets it off the content. [press] (0 to 1, past 1 while it overshoots) swells
 * the pane and what it holds and brightens it. [over] is glass the pane lies on, which it shows over the frost;
 * [export] keeps what this pane drew for glass that lies on it. A pane of a band's host ([GlassHost.withBandPanes]) has
 * its frost drawn by the band.
 */
fun Modifier.glassPane(host: GlassHost, shape: Shape, over: GlassExport? = null, export: GlassExport? = null, press: () -> Float): Modifier {
    val swell = { 1f + SWELL * press() }
    val edged = if (host.dark) this else drawBehind { scale(swell()) { drawPaneEdge(shape, EDGE, outside = true) } }
    val surface: DrawScope.() -> Unit = {
        val outline = shape.createOutline(size, layoutDirection, this)
        drawOutline(outline, host.tint)
        val pressed = press().coerceIn(0f, 1f)
        if (pressed > 0f) drawOutline(outline, Color.White.copy(alpha = pressed * if (host.dark) PRESS_DARK else PRESS_LIGHT))
    }
    val rim: DrawScope.() -> Unit = { drawPaneEdge(shape, if (host.dark) RIM_DARK else RIM_LIGHT, outside = false) }
    val frost = host.frost ?: return edged
        .graphicsLayer {
            scaleX = swell()
            scaleY = swell()
        }
        .drawBehind {
            surface()
            rim()
        }
    val band = host.band
    if (band != null && over == null && export == null && Build.VERSION.SDK_INT >= 33) {
        // Clipped to its shape and swelling as Kyant's layers had it, without a layer of its own.
        return edged.then(GlassPaneElement(band, shape, press))
            .graphicsLayer {
                scaleX = swell()
                scaleY = swell()
                this.shape = shape
                clip = true
            }
            .drawWithContent {
                surface()
                drawContent()
                rim()
            }
    }
    // The frost comes blurred: the pane only bends it.
    val exported = if (export != null) edged.onGloballyPositioned { export.coordinates = it } else edged
    return exported.drawPlainBackdrop(
        backdrop = if (over != null) Combined(frost, over) else frost,
        shape = { shape },
        effects = { lens(host.bezel.toPx(), host.refraction.toPx()) },
        layerBlock = {
            scaleX = swell()
            scaleY = swell()
        },
        // Undoes the swell, so the content behind the pane is not magnified with it.
        onDrawBackdrop = { draw ->
            val grown = swell()
            scale(1 / grown, 1 / grown, Offset.Zero) { draw() }
        },
        exportedBackdrop = export?.layer,
        onDrawSurface = surface,
        onDrawFront = rim,
    )
}

/** [under], then [over] on it. */
private class Combined(private val under: Backdrop, private val over: Backdrop) : Backdrop {
    override val isCoordinatesDependent = true

    override fun DrawScope.drawBackdrop(density: Density, coordinates: LayoutCoordinates?, layerBlock: (GraphicsLayerScope.() -> Unit)?) {
        with(under) { drawBackdrop(density, coordinates, layerBlock) }
        with(over) { drawBackdrop(density, coordinates, layerBlock) }
    }
}

/**
 * The drawer's sheet as glass: the frost under the theme's surface tint at the opacity its labels need ([Glass.surfaceTint],
 * 4.5:1), open at the screen's edges, so only its inner edge has a rim (the left one when it opens from the right). Flat,
 * the tint alone.
 */
fun Modifier.glassSheet(host: GlassHost, tint: Color): Modifier {
    val rim: DrawScope.() -> Unit = {
        val x = if (layoutDirection == LayoutDirection.Rtl) density / 2 else size.width - density / 2
        drawLine(if (host.dark) RIM_DARK else RIM_LIGHT, Offset(x, 0f), Offset(x, size.height), strokeWidth = density)
    }
    val frost = host.frost ?: return drawBehind {
        drawRect(tint)
        rim()
    }
    return this then GlassSheetElement(frost, tint, rim)
}

/**
 * The sheet's frost drawn straight into the window: a rectangle without effects needs no offscreen layer of its own,
 * which would be as big as the sheet and drawn again on every frame the sheet or the frost moves.
 */
private data class GlassSheetElement(val frost: GlassFrost, val tint: Color, val rim: DrawScope.() -> Unit) : ModifierNodeElement<GlassSheetNode>() {
    override fun create() = GlassSheetNode(frost, tint, rim)

    override fun update(node: GlassSheetNode) {
        node.frost = frost
        node.tint = tint
        node.rim = rim
        node.invalidateDraw()
    }
}

private class GlassSheetNode(var frost: GlassFrost, var tint: Color, var rim: DrawScope.() -> Unit) :
    Modifier.Node(),
    DrawModifierNode,
    GlobalPositionAwareModifierNode {
    private var coordinates: LayoutCoordinates? = null

    // The frost lies where the content is: the sheet draws it again as it slides.
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        invalidateDraw()
    }

    // All within the sheet's bounds, as its glass: a Back gesture stretches the sheet's items, not past its rim.
    override fun ContentDrawScope.draw() {
        clipRect {
            with(frost) { drawBackdrop(this@draw, coordinates, null) }
            drawRect(tint)
            this@draw.drawContent()
            rim()
        }
    }
}

/** A 1 px hairline along the pane's outline, just inside it or just outside. */
private fun DrawScope.drawPaneEdge(shape: Shape, color: Color, outside: Boolean) {
    val stroke = density
    val grow = if (outside) stroke / 2 else -stroke / 2
    val bounds = Size(size.width + 2 * grow, size.height + 2 * grow)
    val outline = shape.createOutline(bounds, layoutDirection, this)
    translate(-grow, -grow) { drawOutline(outline, color, style = Stroke(stroke)) }
}

private const val SWELL = 0.1f

// The frost's scale: a 12 dp blur stays about 8 px wide there on a 440 dpi screen.
private const val FROST = 0.25f
private val RIM_DARK = Color(0x33FFFFFF)
private val RIM_LIGHT = Color(0xCCFFFFFF)
private val EDGE = Color(0x24000000)
private const val PRESS_DARK = 0x1F / 255f
private const val PRESS_LIGHT = 0x47 / 255f

// The canvas in the band over frosted content, at the screen edge and where the solid part ends.
private const val LIVE_BAND_EDGE = 0.62f
private const val LIVE_BAND_SOLID = 0.40f

// Over sharp content: flat glass, or live glass with the blur off.
private const val SHARP_BAND_EDGE = 0xF0 / 255f
private const val SHARP_BAND_SOLID = 0xD6 / 255f

// The most panes one band bends; GLASS_BAND_SHADER's arrays hold this many.
private const val MAX_BAND_PANES = 8

// GlassBandNode's uniform record: 5 single values, then the panes' boxes, corners and lenses.
private const val PANES_AT = 5
private const val UNIFORMS = PANES_AT + 10 * MAX_BAND_PANES

/**
 * A band and the panes inside it, over [content]: the frost, and outside the panes the canvas over it. Outside the
 * panes [content] fades out past [solid] (from the band's screen edge, the bottom when [fromBottom]), as the band's
 * gradient mask (DstIn) did in a layer of its own. Within a pane: the frost bent at its rim. No color of its own, so
 * the system's dark override recolors the band as it does the rest. The pane math is Kyant backdrop 2.0.2's lens
 * (internal/Shaders.kt, RoundedRectRefractionShaderString, Apache-2.0): its rounded-rectangle distance, gradient and
 * circle map, without the depth effect; its pane layers' clip to the shape is the coverage at the rim here.
 */
private const val GLASS_BAND_SHADER = """
uniform shader content;
uniform float2 size;
uniform float solid;
uniform float fromBottom;
uniform int paneCount;
uniform float4 paneBox[8];
uniform float4 paneRadii[8];
uniform float2 paneLens[8];

float radiusAt(float2 centered, float4 radii) {
    if (centered.x >= 0.0) return centered.y <= 0.0 ? radii.y : radii.z;
    return centered.y <= 0.0 ? radii.x : radii.w;
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 band(float2 coord) {
    float y = fromBottom > 0.5 ? size.y - coord.y : coord.y;
    float fade = y < solid ? 1.0 : clamp(1.0 - (y - solid) / max(size.y - solid, 1.0), 0.0, 1.0);
    return content.eval(coord) * half(fade);
}

half4 main(float2 coord) {
    // Sampling the layer inside the pane loop can streak the whole screen on SwiftShader.
    float2 at = coord;
    float cover = 0.0;
    for (int i = 0; i < 8; i++) {
        if (i >= paneCount) break;
        float2 halfSize = paneBox[i].zw;
        float2 centered = coord - paneBox[i].xy;
        // Most of the band is outside every pane's box: that costs two compares a pane, not its distance field.
        float2 outside = abs(centered) - halfSize;
        if (max(outside.x, outside.y) >= 0.5) continue;
        float radius = radiusAt(centered, paneRadii[i]);
        float sd = sdRoundedRect(centered, halfSize, radius);
        if (sd >= 0.5) continue;
        float height = paneLens[i].x;
        if (-sd < height) {
            float d = circleMap(1.0 + min(sd, 0.0) / height) * paneLens[i].y;
            float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
            at = coord + d * normalize(gradSdRoundedRect(centered, halfSize, gradRadius));
        }
        cover = clamp(0.5 - sd, 0.0, 1.0);
        break;
    }
    if (cover <= 0.0) return band(coord);
    half4 bent = content.eval(at);
    return cover < 1.0 ? mix(band(coord), bent, half(cover)) : bent;
}
"""
