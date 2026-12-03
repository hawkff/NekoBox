package xyz.nekobyte.nekobox.ui.compose

import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.getColorAttr
import com.google.android.material.R as MaterialR

/**
 * Material 3 in the screen's own colors: the theme Theme.apply gave the activity (palette, night mode, AMOLED,
 * Material You accents, glass), read role by role, so the XML palettes stay the one place colors are written.
 */
@Composable
fun NekoTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    MaterialTheme(colorScheme = remember(context) { colorSchemeOf(context) }) {
        // Text and icons outside a Material surface take the theme's primary text color, as a TextView does.
        val text = remember(context) { Color(context.getColorAttr(android.R.attr.textColorPrimary)) }
        CompositionLocalProvider(LocalContentColor provides text, content = content)
    }
}

/** Every Material 3 color role, as [context]'s theme resolves it. */
fun colorSchemeOf(context: Context): ColorScheme {
    fun color(attr: Int) = Color(context.getColorAttr(attr))
    val elevationTint = context.theme.obtainStyledAttributes(intArrayOf(MaterialR.attr.elevationOverlayEnabled)).run {
        getBoolean(0, true).also { recycle() }
    }
    return lightColorScheme(
        primary = color(R.attr.colorPrimary),
        onPrimary = color(MaterialR.attr.colorOnPrimary),
        primaryContainer = color(MaterialR.attr.colorPrimaryContainer),
        onPrimaryContainer = color(MaterialR.attr.colorOnPrimaryContainer),
        inversePrimary = color(MaterialR.attr.colorPrimaryInverse),
        secondary = color(MaterialR.attr.colorSecondary),
        onSecondary = color(MaterialR.attr.colorOnSecondary),
        secondaryContainer = color(MaterialR.attr.colorSecondaryContainer),
        onSecondaryContainer = color(MaterialR.attr.colorOnSecondaryContainer),
        tertiary = color(MaterialR.attr.colorTertiary),
        onTertiary = color(MaterialR.attr.colorOnTertiary),
        tertiaryContainer = color(MaterialR.attr.colorTertiaryContainer),
        onTertiaryContainer = color(MaterialR.attr.colorOnTertiaryContainer),
        background = color(android.R.attr.colorBackground),
        onBackground = color(MaterialR.attr.colorOnBackground),
        surface = color(MaterialR.attr.colorSurface),
        onSurface = color(MaterialR.attr.colorOnSurface),
        surfaceVariant = color(MaterialR.attr.colorSurfaceVariant),
        onSurfaceVariant = color(MaterialR.attr.colorOnSurfaceVariant),
        // Palettes that turn the elevation overlay off, as AMOLED does, keep raised surfaces at their own tone.
        surfaceTint = if (elevationTint) color(MaterialR.attr.elevationOverlayColor) else Color.Transparent,
        inverseSurface = color(MaterialR.attr.colorSurfaceInverse),
        inverseOnSurface = color(MaterialR.attr.colorOnSurfaceInverse),
        error = color(R.attr.colorError),
        onError = color(MaterialR.attr.colorOnError),
        errorContainer = color(MaterialR.attr.colorErrorContainer),
        onErrorContainer = color(MaterialR.attr.colorOnErrorContainer),
        outline = color(MaterialR.attr.colorOutline),
        outlineVariant = color(MaterialR.attr.colorOutlineVariant),
        surfaceBright = color(MaterialR.attr.colorSurfaceBright),
        surfaceContainer = color(MaterialR.attr.colorSurfaceContainer),
        surfaceContainerHigh = color(MaterialR.attr.colorSurfaceContainerHigh),
        surfaceContainerHighest = color(MaterialR.attr.colorSurfaceContainerHighest),
        surfaceContainerLow = color(MaterialR.attr.colorSurfaceContainerLow),
        surfaceContainerLowest = color(MaterialR.attr.colorSurfaceContainerLowest),
        surfaceDim = color(MaterialR.attr.colorSurfaceDim),
        primaryFixed = color(MaterialR.attr.colorPrimaryFixed),
        primaryFixedDim = color(MaterialR.attr.colorPrimaryFixedDim),
        onPrimaryFixed = color(MaterialR.attr.colorOnPrimaryFixed),
        onPrimaryFixedVariant = color(MaterialR.attr.colorOnPrimaryFixedVariant),
        secondaryFixed = color(MaterialR.attr.colorSecondaryFixed),
        secondaryFixedDim = color(MaterialR.attr.colorSecondaryFixedDim),
        onSecondaryFixed = color(MaterialR.attr.colorOnSecondaryFixed),
        onSecondaryFixedVariant = color(MaterialR.attr.colorOnSecondaryFixedVariant),
        tertiaryFixed = color(MaterialR.attr.colorTertiaryFixed),
        tertiaryFixedDim = color(MaterialR.attr.colorTertiaryFixedDim),
        onTertiaryFixed = color(MaterialR.attr.colorOnTertiaryFixed),
        onTertiaryFixedVariant = color(MaterialR.attr.colorOnTertiaryFixedVariant),
    )
}
