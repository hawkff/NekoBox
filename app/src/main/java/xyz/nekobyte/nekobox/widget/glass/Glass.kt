package xyz.nekobyte.nekobox.widget.glass

import android.content.Context
import android.content.res.Resources
import android.graphics.Color
import android.util.TypedValue
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.getColorAttr

/**
 * Liquid glass, the opt-in look from Settings > Appearance: controls float over the content as
 * panes of glass (ui/compose/NekoGlass.kt draws them). Theme.apply records the setting when an
 * activity starts, so drawing never reads the setting store; a change recreates the activity.
 */
object Glass {
    @Volatile
    var enabled = false
        internal set

    const val DEFAULT_OPACITY = 50
    const val DEFAULT_BLUR_DP = 12

    /** The Glass opacity choice as a scale on the tuned tint alphas: 1 at the default 50 %. */
    @Volatile
    var opacity = 1f
        internal set

    /** The In-app blur choice in dp; at 0 live glass shows its copy of the content unblurred. */
    @Volatile
    var blurDp = DEFAULT_BLUR_DP
        internal set

    /**
     * Takes the stored style choices; a value the pickers do not offer, such as "025" or one from an edited backup,
     * reads as the default.
     */
    internal fun setStyle(res: Resources, opacityChoice: String, blurChoice: String) {
        val opacityPercent = opacityChoice.takeIf { it in res.getStringArray(R.array.glass_opacity_values) }?.toInt() ?: DEFAULT_OPACITY
        opacity = opacityPercent / DEFAULT_OPACITY.toFloat()
        blurDp = blurChoice.takeIf { it in res.getStringArray(R.array.glass_blur_values) }?.toInt() ?: DEFAULT_BLUR_DP
    }

    /** The theme's canvas: its window background color, or the background color. */
    @ColorInt
    fun canvasColor(context: Context): Int {
        val value = TypedValue()
        return if (
            context.theme.resolveAttribute(android.R.attr.windowBackground, value, true) &&
            value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT
        ) {
            value.data
        } else {
            context.getColorAttr(android.R.attr.colorBackground)
        }
    }

    /** Clear glass: the surface color, thin enough that the content shows through, scaled by [opacity]. */
    @ColorInt
    fun tint(context: Context): Int {
        val surface = ColorUtils.setAlphaComponent(context.getColorAttr(com.google.android.material.R.attr.colorSurface), 0xFF)
        // At most 0.42 x 2: the densest choice stays translucent.
        val alpha = (if (ColorUtils.calculateLuminance(surface) < 0.5) 0.24f else 0.42f) * opacity
        return ColorUtils.setAlphaComponent(surface, (alpha * 255).toInt())
    }

    /** Glass for a panel of body text, such as the drawer: opaque enough for its labels over anything behind. */
    @ColorInt
    fun surfaceTint(context: Context): Int {
        val surface = ColorUtils.setAlphaComponent(context.getColorAttr(com.google.android.material.R.attr.colorSurface), 0xFF)
        val alpha = maxOf(
            glassAlpha(surface, context.getColorAttr(android.R.attr.textColorPrimary), target = 4.5),
            glassAlpha(surface, context.getColorAttr(android.R.attr.textColorSecondary), target = 3.0),
        )
        return ColorUtils.setAlphaComponent(surface, (alpha * 255).toInt())
    }
}

/**
 * The lowest opacity of the opaque [tint] at which [text] keeps [target] contrast over the worst
 * content that can pass behind the glass: white behind text lighter than the tint, black behind
 * darker text. Text that misses the target on the solid tint keeps what it has there, which only
 * a nearly solid tint does, so the result stops at [max].
 */
internal fun glassAlpha(@ColorInt tint: Int, @ColorInt text: Int, min: Float = 0.5f, max: Float = 0.92f, target: Double = 4.5): Float {
    val worst = if (ColorUtils.calculateLuminance(text) > ColorUtils.calculateLuminance(tint)) Color.WHITE else Color.BLACK
    val goal = target.coerceAtMost(ColorUtils.calculateContrast(text, tint))
    var alpha = min
    while (alpha < max) {
        if (ColorUtils.calculateContrast(text, ColorUtils.blendARGB(worst, tint, alpha)) >= goal) return alpha
        alpha += 0.02f
    }
    return max
}
