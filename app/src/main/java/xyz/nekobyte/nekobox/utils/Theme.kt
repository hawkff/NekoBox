package xyz.nekobyte.nekobox.utils

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.widget.glass.Glass

object Theme {

    const val RED = 1
    const val PINK_SSR = 2
    const val PINK = 3
    const val PURPLE = 4
    const val DEEP_PURPLE = 5
    const val INDIGO = 6
    const val BLUE = 7
    const val LIGHT_BLUE = 8
    const val CYAN = 9
    const val TEAL = 10
    const val GREEN = 11
    const val LIGHT_GREEN = 12
    const val LIME = 13
    const val YELLOW = 14
    const val AMBER = 15
    const val ORANGE = 16
    const val DEEP_ORANGE = 17
    const val BROWN = 18
    const val GRAY = 19
    const val BLUE_GREY = 20
    const val BLACK = 21
    const val VERDANT_MINT = 22
    const val DRACULA = 23
    const val DYNAMIC = 24
    const val DARK_HIGH_CONTRAST = 25
    const val DRACULA_M3 = 26
    const val NORD = 27
    const val MONOKAI = 28
    const val AYU = 29
    const val CATPPUCCIN = 30
    const val AMOLED = 31

    /** The highest theme id; the local API and [darkOnly] accept ids up to it. */
    const val LAST = AMOLED

    /**
     * Themes that only make sense in dark mode: selecting one forces night mode
     * on so its dark canvas (values-night) takes effect, and the prior night
     * setting is restored on exit (see SettingsBehavior.pickTheme). Dracula was
     * the first such theme; the modern M3 themes are dark-only too.
     */
    val DARK_ONLY_THEMES = setOf(
        DRACULA,
        DARK_HIGH_CONTRAST,
        DRACULA_M3,
        NORD,
        MONOKAI,
        AYU,
        CATPPUCCIN,
        AMOLED,
    )

    private fun defaultTheme() = DARK_HIGH_CONTRAST

    /** A fresh install has no theme set and gets the default, which is dark-only. */
    fun darkOnly(theme: Int = DataStore.appTheme) = (if (theme in RED..LAST) theme else defaultTheme()) in DARK_ONLY_THEMES

    /**
     * Metadata for a theme shown in the modern named picker.
     *
     * @param id          one of the Theme int constants above (persisted to appTheme)
     * @param nameRes     display name string resource
     * @param previewColor fill color for the preview swatch shown next to the name
     * @param ringColor   optional circumference-ring color; when non-zero the swatch
     *                    is drawn as [previewColor] fill + a thin [ringColor] frame.
     *                    The two black themes use it: AMOLED is black with a white ring,
     *                    Dark High Contrast black with its green ring.
     */
    data class ThemeInfo(
        val id: Int,
        val nameRes: Int,
        val previewColor: Int,
        val ringColor: Int = 0,
    )

    /**
     * Modern, full-fledged M3 themes presented by name in the picker dialog.
     * The legacy single-accent palettes stay behind the "Legacy colors…" grid.
     * Order here is the display order in the dialog.
     */
    val MODERN_THEMES: List<ThemeInfo> = listOf(
        ThemeInfo(
            DARK_HIGH_CONTRAST,
            R.string.theme_dark_high_contrast,
            R.color.dhc_background,
            R.color.dhc_primary,
        ),
        ThemeInfo(AMOLED, R.string.theme_amoled, R.color.amoled_background, R.color.white),
        ThemeInfo(DRACULA_M3, R.string.theme_dracula_m3, R.color.draculam3_primary),
        ThemeInfo(NORD, R.string.theme_nord, R.color.nord_primary),
        ThemeInfo(MONOKAI, R.string.theme_monokai, R.color.monokai_primary),
        ThemeInfo(AYU, R.string.theme_ayu, R.color.ayu_primary),
        ThemeInfo(CATPPUCCIN, R.string.theme_catppuccin, R.color.catppuccin_primary),
        ThemeInfo(DYNAMIC, R.string.theme_dynamic, R.color.color_dynamic_swatch),
    )

    /**
     * Themes a context: the structural base (app or dialog window), the shared
     * overlay with every role and semantic default, then the palette with the
     * wallpaper's colors when they are on ([applyColors]). Layering at
     * runtime keeps each palette written once for both window kinds. The base is
     * re-applied explicitly because setTheme is a no-op when the base is unchanged,
     * and a palette switch must not keep values a previous palette set.
     */
    fun apply(context: Context, theme: Int = DataStore.appTheme, dialog: Boolean = false) {
        Glass.enabled = DataStore.liquidGlass
        Glass.setStyle(context.resources, DataStore.glassOpacity, DataStore.glassBlur)
        val base = if (dialog) R.style.Theme_NekoBox_Dialog else R.style.Theme_NekoBox
        context.setTheme(base)
        context.theme.apply {
            applyStyle(base, true)
            applyStyle(R.style.ThemeOverlay_NekoBox_Common, true)
            if (Glass.enabled) applyStyle(R.style.ThemeOverlay_NekoBox_GlassDefaults, true)
            applyColors(this, theme, materialYou(theme))
            if (Glass.enabled) {
                applyStyle(R.style.ThemeOverlay_NekoBox_Glass, true)
                // shortcut: blur is read once per screen, so battery saver turning it off mid-screen leaves
                // translucent dialogs over a sharp screen until the next one; listen for blur changes if that matters.
                if (Build.VERSION.SDK_INT >= 31 && context is Activity && context.windowManager.isCrossWindowBlurEnabled) {
                    applyStyle(R.style.ThemeOverlay_NekoBox_GlassDialogs, true)
                }
            }
            // The dark schemes paint the app canvas via windowBackground; a dialog keeps its frame.
            if (dialog) applyStyle(R.style.ThemeOverlay_NekoBox_DialogWindow, true)
        }
    }

    fun applyDialog(context: Context) = apply(context, dialog = true)

    /** Wallpaper colors are on: the Material You switch or the Dynamic theme, where the system has them. */
    fun materialYou(theme: Int = DataStore.appTheme) = DynamicColors.isDynamicColorAvailable() && (theme == DYNAMIC || DataStore.materialYou)

    /**
     * The palette, then the wallpaper's colors over it with [materialYou]. A dark-only theme has its own canvas and
     * keeps it, text and status colors included, taking only the wallpaper's accents; a single-hue palette is only an
     * accent, so it becomes Dynamic.
     */
    fun applyColors(t: Resources.Theme, theme: Int, materialYou: Boolean) {
        val ownCanvas = darkOnly(theme)
        t.applyStyle(palette(if (materialYou && !ownCanvas) DYNAMIC else theme), true)
        if (materialYou) {
            val wallpaper = com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_DayNight
            t.applyStyle(if (ownCanvas) R.style.ThemeOverlay_NekoBox_DynamicAccents else wallpaper, true)
        }
    }

    fun palette(theme: Int): Int = when (theme) {
        RED -> R.style.ThemeOverlay_NekoBox_Palette_Red

        PINK -> R.style.ThemeOverlay_NekoBox_Palette_Pink

        PINK_SSR -> R.style.ThemeOverlay_NekoBox_Palette_Pink_SSR

        PURPLE -> R.style.ThemeOverlay_NekoBox_Palette_Purple

        DEEP_PURPLE -> R.style.ThemeOverlay_NekoBox_Palette_DeepPurple

        INDIGO -> R.style.ThemeOverlay_NekoBox_Palette_Indigo

        BLUE -> R.style.ThemeOverlay_NekoBox_Palette_Blue

        LIGHT_BLUE -> R.style.ThemeOverlay_NekoBox_Palette_LightBlue

        CYAN -> R.style.ThemeOverlay_NekoBox_Palette_Cyan

        TEAL -> R.style.ThemeOverlay_NekoBox_Palette_Teal

        GREEN -> R.style.ThemeOverlay_NekoBox_Palette_Green

        LIGHT_GREEN -> R.style.ThemeOverlay_NekoBox_Palette_LightGreen

        LIME -> R.style.ThemeOverlay_NekoBox_Palette_Lime

        YELLOW -> R.style.ThemeOverlay_NekoBox_Palette_Yellow

        AMBER -> R.style.ThemeOverlay_NekoBox_Palette_Amber

        ORANGE -> R.style.ThemeOverlay_NekoBox_Palette_Orange

        DEEP_ORANGE -> R.style.ThemeOverlay_NekoBox_Palette_DeepOrange

        BROWN -> R.style.ThemeOverlay_NekoBox_Palette_Brown

        GRAY -> R.style.ThemeOverlay_NekoBox_Palette_Gray

        BLUE_GREY -> R.style.ThemeOverlay_NekoBox_Palette_BlueGrey

        BLACK -> R.style.ThemeOverlay_NekoBox_Palette_Black

        VERDANT_MINT -> R.style.ThemeOverlay_NekoBox_Palette_VerdantMint

        // The legacy Dracula id keeps working; it applies the same official palette.
        DRACULA, DRACULA_M3 -> R.style.ThemeOverlay_NekoBox_Palette_DraculaM3

        DARK_HIGH_CONTRAST -> R.style.ThemeOverlay_NekoBox_Palette_DarkHighContrast

        NORD -> R.style.ThemeOverlay_NekoBox_Palette_Nord

        MONOKAI -> R.style.ThemeOverlay_NekoBox_Palette_Monokai

        AYU -> R.style.ThemeOverlay_NekoBox_Palette_Ayu

        CATPPUCCIN -> R.style.ThemeOverlay_NekoBox_Palette_Catppuccin

        AMOLED -> R.style.ThemeOverlay_NekoBox_Palette_Amoled

        DYNAMIC -> R.style.ThemeOverlay_NekoBox_Palette_Dynamic

        else -> palette(defaultTheme())
    }

    var currentNightMode = -1
    fun getNightMode(): Int {
        if (currentNightMode == -1) {
            currentNightMode = DataStore.nightTheme
        }
        return nightMode(DataStore.appTheme, currentNightMode)
    }

    // A dark-only palette has no light canvas, so it stays dark whatever the night setting says.
    fun nightMode(theme: Int, setting: Int) = if (darkOnly(theme)) AppCompatDelegate.MODE_NIGHT_YES else getNightMode(setting)

    fun getNightMode(mode: Int): Int = when (mode) {
        0 -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        1 -> AppCompatDelegate.MODE_NIGHT_YES
        2 -> AppCompatDelegate.MODE_NIGHT_NO
        else -> AppCompatDelegate.MODE_NIGHT_AUTO_BATTERY
    }

    fun usingNightMode(): Boolean = darkOnly() || when (DataStore.nightTheme) {
        1 -> true
        2 -> false
        else -> (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    fun applyNightTheme() {
        AppCompatDelegate.setDefaultNightMode(getNightMode())
    }
}
