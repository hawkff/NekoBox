package xyz.nekobyte.nekobox.ui.compose

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.widget.glass.Glass

/**
 * Liquid glass for a Compose screen, as the View screens draw it (widget/glass): panes float over the content and
 * refract it at their rims, and the content fades into the canvas beneath the top bar. The screen's content is
 * recorded only on Android 13+ with liquid glass on ([live]); older versions draw the panes as a flat tint, as the
 * View glass does there. Screens use this file only: the library behind it can change without them.
 */
@Stable
class GlassHost internal constructor(
    /** The screen's content as recorded for the panes; null while glass is flat. */
    internal val layer: LayerBackdrop?,
    internal val canvas: Color,
    internal val tint: Color,
    internal val blur: Dp,
    internal val bezel: Dp,
    internal val refraction: Dp,
) {
    val live get() = layer != null
    internal val dark = canvas.luminance() < 0.5f
}

/**
 * Liquid glass for this screen, or null while the setting is off. Settings changes recreate the activity. Without
 * [live] the panes stay flat, as below Android 13: nothing is recorded behind them.
 */
@Composable
fun rememberGlassHost(live: Boolean = true): GlassHost? {
    if (!Glass.enabled) return null
    val context = LocalContext.current
    val canvas = remember(context) { Color(Glass.canvasColor(context)) }
    val bezel = dimensionResource(R.dimen.glass_bezel)
    val refraction = dimensionResource(R.dimen.glass_refraction)
    val layer = if (live && Build.VERSION.SDK_INT >= 33) {
        // The canvas first: the recording is the whole window behind the panes, not only what the content paints.
        rememberLayerBackdrop {
            drawRect(canvas)
            drawContent()
        }
    } else {
        null
    }
    return remember(context, layer) { GlassHost(layer, canvas, Color(Glass.tint(context)), Glass.blurDp.dp, bezel, refraction) }
}

/** The content the panes show, beneath them. One per screen; the panes must not sit inside it. */
fun Modifier.glassContent(host: GlassHost?): Modifier = host?.layer?.let { layerBackdrop(it) } ?: this

/**
 * The scroll edge band below the top bar: the content passing under it frosts (live) and fades into the canvas, so
 * the bar's text reads over anything. Solid down to [solid], then fading out over the rest of the height.
 */
fun Modifier.glassBand(host: GlassHost, solid: Dp): Modifier {
    val layer = host.layer ?: return drawBehind {
        val end = solid.toPx() / size.height
        drawRect(Brush.verticalGradient(0f to host.canvas.copy(alpha = SHARP_BAND_EDGE), end to host.canvas.copy(alpha = SHARP_BAND_SOLID), 1f to Color.Transparent))
    }
    // The canvas over the frosted content: denser at the screen edge, denser still without blur.
    val (edge, inner) = if (host.blur > 0.dp) LIVE_BAND_EDGE to LIVE_BAND_SOLID else SHARP_BAND_EDGE to SHARP_BAND_SOLID
    return drawBackdrop(
        backdrop = layer,
        shape = { RectangleShape },
        effects = { blur(host.blur.toPx()) },
        highlight = null,
        shadow = null,
        onDrawSurface = {
            val end = solid.toPx() / size.height
            drawRect(Brush.verticalGradient(0f to host.canvas.copy(alpha = edge), end to host.canvas.copy(alpha = inner), 1f to host.canvas.copy(alpha = inner)))
        },
        onDrawFront = {
            val end = solid.toPx() / size.height
            drawRect(Brush.verticalGradient(0f to Color.Black, end to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
        },
    )
}

/**
 * A pane of glass in [shape]: frosted and bent at its rim (live) under the theme's glass tint, with a hairline rim,
 * and on light canvases a soft edge that sets it off the content. [press] (0 to 1, past 1 while it overshoots) swells
 * the pane and what it holds and brightens it, as the View glass does for a pressed button.
 */
fun Modifier.glassPane(host: GlassHost, shape: Shape, press: () -> Float): Modifier {
    val swell = { 1f + SWELL * press() }
    val edged = if (host.dark) this else drawBehind { scale(swell()) { drawPaneEdge(shape, EDGE, outside = true) } }
    val surface: DrawScope.() -> Unit = {
        val outline = shape.createOutline(size, layoutDirection, this)
        drawOutline(outline, host.tint)
        val pressed = press().coerceIn(0f, 1f)
        if (pressed > 0f) drawOutline(outline, Color.White.copy(alpha = pressed * if (host.dark) PRESS_DARK else PRESS_LIGHT))
    }
    val rim: DrawScope.() -> Unit = { drawPaneEdge(shape, if (host.dark) RIM_DARK else RIM_LIGHT, outside = false) }
    val layer = host.layer ?: return edged
        .graphicsLayer {
            scaleX = swell()
            scaleY = swell()
        }
        .drawBehind {
            surface()
            rim()
        }
    return edged.drawBackdrop(
        backdrop = layer,
        shape = { shape },
        effects = {
            blur(host.blur.toPx())
            lens(host.bezel.toPx(), host.refraction.toPx())
        },
        highlight = null,
        shadow = null,
        // Scaled through the library, so the content behind the pane is not magnified with it.
        layerBlock = {
            scaleX = swell()
            scaleY = swell()
        },
        onDrawSurface = surface,
        onDrawFront = rim,
    )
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
private val RIM_DARK = Color(0x33FFFFFF)
private val RIM_LIGHT = Color(0xCCFFFFFF)
private val EDGE = Color(0x24000000)
private const val PRESS_DARK = 0x1F / 255f
private const val PRESS_LIGHT = 0x47 / 255f

// The canvas in the band over frosted content, at the screen edge and where the solid part ends (GlassDrawable's dims).
private const val LIVE_BAND_EDGE = 0.62f
private const val LIVE_BAND_SOLID = 0.40f

// Over sharp content: flat glass, or live glass with the blur off.
private const val SHARP_BAND_EDGE = 0xF0 / 255f
private const val SHARP_BAND_SOLID = 0xD6 / 255f
