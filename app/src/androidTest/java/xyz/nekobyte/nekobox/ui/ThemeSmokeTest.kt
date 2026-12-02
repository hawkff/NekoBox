package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.Window
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.databinding.LayoutProfileBinding
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.resolveStyle
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.widget.BlackHole
import xyz.nekobyte.nekobox.widget.OrbRing
import java.io.File

@RunWith(AndroidJUnit4::class)
class ThemeSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val allThemes = Theme.RED..Theme.LAST

    private fun configured(night: Boolean): Context {
        val config = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return app.createConfigurationContext(config)
    }

    // Theme.apply adds the wallpaper's colors for Dynamic, and for every theme with the Material You switch on.
    private fun themed(theme: Int, night: Boolean, dialog: Boolean = false): Context {
        val base = if (dialog) R.style.Theme_NekoBox_Dialog else R.style.Theme_NekoBox
        return ContextThemeWrapper(configured(night), base).also { Theme.apply(it, theme, dialog) }
    }

    /** Runs [block] with the Material You switch off, then on where the system has dynamic color. */
    private fun withMaterialYou(block: (Boolean) -> Unit) {
        val saved = DataStore.materialYou
        try {
            for (on in if (DynamicColors.isDynamicColorAvailable()) listOf(false, true) else listOf(false)) {
                DataStore.materialYou = on
                block(on)
            }
        } finally {
            DataStore.materialYou = saved
        }
    }

    /**
     * A palette that leaves an attr unresolved throws "Failed to resolve attribute" at
     * inflation and makes getColorAttr fall back to transparent. Every palette must
     * resolve what the layouts use, for both window kinds.
     */
    @Test
    fun everyPaletteResolvesLayoutAttrs() {
        val layouts = intArrayOf(
            R.layout.layout_appbar,
            R.layout.layout_backup,
            R.layout.layout_import,
            R.layout.item_keyboard_key,
            R.layout.layout_profile,
            R.layout.layout_profile_compact,
            R.layout.layout_profile_section,
            R.layout.layout_route_item,
        )
        for (id in allThemes) {
            for (dialog in booleanArrayOf(false, true)) {
                val ctx = themed(id, night = false, dialog = dialog)
                val inflater = LayoutInflater.from(ctx)
                // Views start animators while they inflate, which needs a Looper thread on older Android.
                instrumentation.runOnMainSync { for (layout in layouts) inflater.inflate(layout, null) }
                for (attr in intArrayOf(com.google.android.material.R.attr.colorSurfaceContainerHigh, R.attr.appBarBackgroundColor, R.attr.colorPrimaryText)) {
                    assertNotEquals("theme $id dialog=$dialog: attr unresolved", Color.TRANSPARENT, ctx.getColorAttr(attr))
                }
            }
        }
    }

    /** The compact profile row holds every view of the card, so the card's binding reads it. */
    @Test
    fun compactProfileRowBindsLikeTheCard() {
        val inflater = LayoutInflater.from(themed(Theme.RED, night = false))
        instrumentation.runOnMainSync { LayoutProfileBinding.bind(inflater.inflate(R.layout.layout_profile_compact, null)) }
    }

    /**
     * Text-like accents (dialog buttons, chip text, protocol label) must read on the
     * surface at 4.5:1, and the connect button's lit ring on its fill at 3:1, in every mode a palette can
     * be shown in. Dark-only palettes force night mode, so day is not checked for them.
     */
    @Test
    fun everyPaletteMeetsContrastFloors() {
        val failures = mutableListOf<String>()
        withMaterialYou { materialYou ->
            for (id in allThemes) {
                val modes = if (id in Theme.DARK_ONLY_THEMES) listOf(true) else listOf(false, true)
                for (night in modes) checkContrast(id, night, materialYou, failures)
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun checkContrast(id: Int, night: Boolean, materialYou: Boolean, failures: MutableList<String>) {
        val ctx = themed(id, night)
        val surface = ctx.getColorAttr(com.google.android.material.R.attr.colorSurface)
        fun check(label: String, fg: Int, bg: Int, floor: Double) {
            val ratio = ColorUtils.calculateContrast(fg, bg)
            if (ratio < floor) failures += "theme $id night=$night materialYou=$materialYou $label %.2f:1 (needs %.1f)".format(ratio, floor)
        }
        check("primaryOrTextPrimary/surface", ctx.getColorAttr(R.attr.primaryOrTextPrimary), surface, 4.5)
        check("protocolColor/surface", ctx.getColorAttr(R.attr.protocolColor), surface, 4.5)
        // The ring lights in the blue of a dark theme, or the deeper blue of a light one, as ServiceButton picks.
        val dark = ColorUtils.calculateLuminance(ctx.getColorAttr(android.R.attr.textColorPrimary)) > 0.5
        val orb = ctx.getColorAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        // The rim as drawn: that blue at its own alpha over the orb's fill.
        val rim = ColorUtils.setAlphaComponent(if (dark) BlackHole.BLUE_MID else BlackHole.BLUE_EDGE, (OrbRing.RIM_ALPHA * 255).toInt())
        check("orb rim/orb", ColorUtils.compositeColors(rim, orb), orb, 3.0)
        // Checked filter chips: on-container text over the (possibly translucent) container.
        val container = ColorUtils.compositeColors(
            ctx.getColorAttr(com.google.android.material.R.attr.colorSecondaryContainer),
            surface,
        )
        check("onSecondaryContainer/container", ctx.getColorAttr(com.google.android.material.R.attr.colorOnSecondaryContainer), container, 4.5)
    }

    /**
     * AMOLED's text, hints and status colors on each of its surfaces: the black canvas, sheets and menus, the
     * orb plate, the raised dialog and the variant fields. Hints are small text, so they need 4.5:1 like the rest.
     */
    @Test
    fun amoledTextReadsOnEverySurface() {
        val failures = mutableListOf<String>()
        withMaterialYou { materialYou -> checkAmoledText(materialYou, failures) }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun checkAmoledText(materialYou: Boolean, failures: MutableList<String>) {
        val ctx = themed(Theme.AMOLED, night = true)
        val dialog = ContextThemeWrapper(ctx, ctx.resolveStyle(com.google.android.material.R.attr.materialAlertDialogTheme))
        val surfaces = mapOf(
            "canvas" to ctx.getColorAttr(android.R.attr.colorBackground),
            "surfaceContainerLow" to ctx.getColorAttr(com.google.android.material.R.attr.colorSurfaceContainerLow),
            "surfaceContainerHigh" to ctx.getColorAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh),
            "surfaceVariant" to ctx.getColorAttr(com.google.android.material.R.attr.colorSurfaceVariant),
            "dialog" to dialog.getColorAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh),
        )
        val texts = mapOf(
            "textColorPrimary" to android.R.attr.textColorPrimary,
            "textColorSecondary" to android.R.attr.textColorSecondary,
            "textColorHint" to android.R.attr.textColorHint,
            "primaryOrTextPrimary" to R.attr.primaryOrTextPrimary,
            "speedTextColor" to R.attr.speedTextColor,
            "statusConnectedColor" to R.attr.statusConnectedColor,
            "statusStoppedColor" to R.attr.statusStoppedColor,
            "statusConnectingColor" to R.attr.statusConnectingColor,
        )
        for ((surfaceName, surface) in surfaces) {
            for ((textName, attr) in texts) {
                val ratio = ColorUtils.calculateContrast(ctx.getColorAttr(attr), surface)
                if (ratio < 4.5) failures += "materialYou=$materialYou $textName/$surfaceName %.2f:1".format(ratio)
            }
        }
        // The canvas is black and a dialog stands off it.
        assertEquals(Color.BLACK, surfaces.getValue("canvas"))
        assertNotEquals(Color.BLACK, surfaces.getValue("dialog"))
    }

    /** The fill [window] draws behind its content: its background drawable, read at its middle. */
    private fun frameColor(window: Window): Int {
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        window.decorView.background.apply { setBounds(0, 0, 400, 400) }.draw(Canvas(bitmap))
        return bitmap.getPixel(200, 200)
    }

    /**
     * AMOLED's floating windows stand off its black screen as drawn: a dialog activity's frame (the profile switcher),
     * an alert dialog, a glass alert dialog (layered as Theme.apply does where cross-window blur is on, still
     * translucent) and a popup menu. Another palette's dialog activity keeps its surface color.
     */
    @Test
    fun amoledFloatingWindowsStandOffTheBlackScreen() {
        val savedTheme = DataStore.appTheme
        val raised = app.getColor(R.color.amoled_surface_high)
        fun near(expected: Int, actual: Int) = listOf(Color::red, Color::green, Color::blue).all { channel ->
            kotlin.math.abs(channel(expected) - channel(actual)) <= 1
        }
        try {
            for ((theme, frame) in listOf(Theme.AMOLED to raised, Theme.NORD to app.getColor(R.color.nord_surface))) {
                DataStore.appTheme = theme
                Theme.currentNightMode = -1
                ActivityScenario.launch(SwitchActivity::class.java).use { scenario ->
                    scenario.onActivity { assertEquals("theme $theme dialog activity", frame, frameColor(it.window)) }
                }
            }
            DataStore.appTheme = Theme.AMOLED
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val alert = MaterialAlertDialogBuilder(activity).setMessage(R.string.app_name).show()
                    assertTrue("alert", near(raised, frameColor(alert.window!!)))
                    alert.dismiss()
                    if (Build.VERSION.SDK_INT >= 31) {
                        val glassTheme = activity.resources.newTheme().apply {
                            setTo(activity.theme)
                            applyStyle(R.style.ThemeOverlay_NekoBox_GlassDialogs, true)
                        }
                        val glass = MaterialAlertDialogBuilder(ContextThemeWrapper(activity, glassTheme)).setMessage(R.string.app_name).show()
                        val fill = frameColor(glass.window!!)
                        assertTrue("glass alert %08X".format(fill), near(raised, fill) && Color.alpha(fill) < 0xFF)
                        glass.dismiss()
                    }
                    val popup = ResourcesCompat.getDrawable(activity.resources, R.drawable.bg_popup_menu, activity.theme)!!
                    val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
                    popup.apply { setBounds(0, 0, 100, 100) }.draw(Canvas(bitmap))
                    assertEquals("popup menu", app.getColor(R.color.amoled_surface_low), bitmap.getPixel(50, 50))
                }
            }
        } finally {
            DataStore.appTheme = savedTheme
            Theme.currentNightMode = -1
        }
    }

    /**
     * With the Material You switch on, AMOLED keeps its black canvas and bars and takes the wallpaper's dark accent,
     * and a legacy palette shows the wallpaper's colors as Dynamic does.
     */
    @Test
    fun materialYouKeepsAmoledBlackAndGivesLegacyColorsTheWallpaper() {
        assumeTrue(DynamicColors.isDynamicColorAvailable())
        fun wallpaperPrimary(night: Boolean) = ContextThemeWrapper(configured(night), R.style.Theme_NekoBox).apply {
            theme.applyStyle(com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_DayNight, true)
        }.getColorAttr(R.attr.colorPrimary)
        val saved = DataStore.materialYou
        DataStore.materialYou = true
        try {
            val amoled = themed(Theme.AMOLED, night = true)
            for (attr in intArrayOf(android.R.attr.colorBackground, android.R.attr.windowBackground, R.attr.appBarBackgroundColor)) {
                assertEquals(Color.BLACK, amoled.getColorAttr(attr))
            }
            assertEquals(wallpaperPrimary(true), amoled.getColorAttr(R.attr.colorPrimary))
            assertNotEquals(app.getColor(R.color.amoled_primary), amoled.getColorAttr(R.attr.colorPrimary))
            for (night in listOf(false, true)) {
                val red = themed(Theme.RED, night)
                assertEquals(wallpaperPrimary(night), red.getColorAttr(R.attr.colorPrimary))
                assertNotEquals(app.getColor(R.color.material_red_500), red.getColorAttr(R.attr.colorPrimary))
                assertEquals(
                    themed(Theme.DYNAMIC, night).getColorAttr(R.attr.appBarBackgroundColor),
                    red.getColorAttr(R.attr.appBarBackgroundColor),
                )
            }
        } finally {
            DataStore.materialYou = saved
        }
    }

    /**
     * Launches the main screen under every theme in both modes and stores screenshots;
     * the apps screen (chips, search field, list switches) for a representative subset.
     */
    @Test
    fun mainActivityLaunchesUnderEveryTheme() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                app.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        val out = File(app.getExternalFilesDir(null), "theme-shots").apply { mkdirs() }
        val appsScreenThemes = setOf(Theme.PINK, Theme.YELLOW, Theme.DEEP_PURPLE, Theme.BLACK, Theme.NORD)
        fun select(theme: Int, night: Int) {
            DataStore.appTheme = theme
            DataStore.nightTheme = night
            Theme.currentNightMode = -1
            instrumentation.runOnMainSync {
                AppCompatDelegate.setDefaultNightMode(Theme.getNightMode())
            }
        }
        fun shoot(activity: Class<out ThemedActivity>, name: String) {
            ActivityScenario.launch(activity).use {
                instrumentation.waitForIdleSync()
                Thread.sleep(1200) // bottom bar slide-in / list load settle
                val shot = instrumentation.uiAutomation.takeScreenshot()
                File(out, name).outputStream().use { stream ->
                    shot.compress(Bitmap.CompressFormat.PNG, 100, stream)
                }
            }
        }
        val savedTheme = DataStore.appTheme
        val savedNight = DataStore.nightTheme
        try {
            for (id in allThemes) {
                for ((modeName, night) in mapOf("light" to 2, "dark" to 1)) {
                    select(id, night)
                    shoot(MainActivity::class.java, "%02d-%s.png".format(id, modeName))
                    if (id in appsScreenThemes) shoot(AppManagerActivity::class.java, "%02d-%s-apps.png".format(id, modeName))
                }
            }
        } finally {
            select(savedTheme, savedNight)
        }
    }
}
