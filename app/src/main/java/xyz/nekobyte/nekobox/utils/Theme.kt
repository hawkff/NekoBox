package xyz.nekobyte.nekobox.utils

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.widget.glass.Glass

object Theme {

    /** Ids 1..22 named the single-accent palettes, retired: [current] reads them as [DYNAMIC]. */
    val RETIRED_ACCENTS = 1..22

    /** The first Dracula id, which [current] reads as [DRACULA_M3]. */
    const val RETIRED_DRACULA = 23
    const val DYNAMIC = 24
    const val DARK_HIGH_CONTRAST = 25
    const val DRACULA_M3 = 26
    const val NORD = 27
    const val MONOKAI = 28
    const val AYU = 29
    const val CATPPUCCIN = 30
    const val AMOLED = 31

    /** The highest theme id; the local API accepts ids up to it. */
    const val LAST = AMOLED

    /**
     * Themes that only make sense in dark mode: selecting one forces night mode
     * on so its dark canvas (values-night) takes effect, and the prior night
     * setting is restored on exit (see SettingsBehavior.pickTheme).
     */
    val DARK_ONLY_THEMES = setOf(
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
    fun darkOnly(theme: Int = DataStore.appTheme) = current(theme) in DARK_ONLY_THEMES

    /** The theme a stored [theme] id applies: a retired id its successor, an unknown one (0 is unset) the default. */
    fun current(theme: Int): Int = when (theme) {
        in RETIRED_ACCENTS -> DYNAMIC
        RETIRED_DRACULA -> DRACULA_M3
        in DYNAMIC..LAST -> theme
        else -> defaultTheme()
    }

    /** A stored id is a long: one outside Int's range is unknown, not the id its low 32 bits name. */
    fun current(stored: Long): Int = if (stored.toInt().toLong() == stored) current(stored.toInt()) else defaultTheme()

    /**
     * Stores a retired id once as the theme it applies, so Settings, backups and the local API name that theme. The main
     * and background processes both run it at start: the row is rewritten only while it still holds the [read] value,
     * so a theme either process picked meanwhile stays.
     */
    fun migrateStoredTheme(read: KeyValuePair? = PublicDatabase.kvPairDao[Key.APP_THEME]) {
        val row = read ?: return
        // A row that does not read is left as it is.
        val stored = runCatching { row.long }.getOrNull() ?: return
        val theme = KeyValuePair(Key.APP_THEME).put(current(stored).toLong())
        if (theme.long == stored) return
        // In a Room transaction, so the other process's settings cache learns of the change.
        PublicDatabase.instance.runInTransaction {
            PublicDatabase.instance.openHelper.writableDatabase.execSQL(
                "UPDATE `KeyValuePair` SET `valueType` = ?, `value` = ? WHERE `key` = ? AND `valueType` = ? AND `value` = ?",
                arrayOf<Any>(theme.valueType, theme.value, Key.APP_THEME, row.valueType, row.value),
            )
        }
        DataStore.configurationStore.refreshBlocking()
    }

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
     * The themes presented by name in the picker dialog, in display order.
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
    fun materialYou(theme: Int = DataStore.appTheme) = DynamicColors.isDynamicColorAvailable() && (current(theme) == DYNAMIC || DataStore.materialYou)

    /**
     * The palette, then the wallpaper's colors over it with [materialYou]. A dark-only theme has its own canvas and
     * keeps it, text and status colors included, taking only the wallpaper's accents.
     */
    fun applyColors(t: Resources.Theme, theme: Int, materialYou: Boolean) {
        val ownCanvas = darkOnly(theme)
        t.applyStyle(palette(theme), true)
        if (materialYou) {
            val wallpaper = com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_DayNight
            t.applyStyle(if (ownCanvas) R.style.ThemeOverlay_NekoBox_DynamicAccents else wallpaper, true)
        }
    }

    fun palette(theme: Int): Int = when (current(theme)) {
        DRACULA_M3 -> R.style.ThemeOverlay_NekoBox_Palette_DraculaM3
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
