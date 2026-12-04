package xyz.nekobyte.nekobox.utils

import android.app.Application
import android.view.ContextThemeWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.getColorAttr

// Android 13 and later always have dynamic color, so the switch is offered here; API 30 has none.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ThemeMaterialYouTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setup() {
        ConfigBuilderTestEnv.reset()
        DataStore.materialYou = false
    }

    private fun themed(theme: Int) = ContextThemeWrapper(app, R.style.Theme_NekoBox).also { Theme.apply(it, theme) }

    private fun color(theme: Int, attr: Int) = themed(theme).getColorAttr(attr)

    @Test
    @Config(qualifiers = "night")
    fun canvasThemesKeepTheirCanvasAndTakeWallpaperAccents() {
        val wallpaperPrimary = app.getColor(android.R.color.system_primary_dark)
        assertEquals(app.getColor(R.color.nord_primary), color(Theme.NORD, R.attr.colorPrimary))

        DataStore.materialYou = true
        assertEquals(app.getColor(R.color.nord_background), color(Theme.NORD, android.R.attr.windowBackground))
        assertEquals(app.getColor(R.color.nord_green), color(Theme.NORD, R.attr.statusConnectedColor))
        assertEquals(wallpaperPrimary, color(Theme.NORD, R.attr.colorPrimary))
        assertEquals(wallpaperPrimary, color(Theme.NORD, R.attr.primaryOrTextPrimary))

        assertEquals(app.getColor(R.color.amoled_background), color(Theme.AMOLED, android.R.attr.windowBackground))
        assertEquals(app.getColor(R.color.amoled_background), color(Theme.AMOLED, R.attr.appBarBackgroundColor))
        assertEquals(wallpaperPrimary, color(Theme.AMOLED, R.attr.colorPrimary))
    }

    @Test
    fun legacyColorsLookLikeDynamicByDay() = legacyColorsLookLikeDynamic()

    @Test
    @Config(qualifiers = "night")
    fun legacyColorsLookLikeDynamicAtNight() = legacyColorsLookLikeDynamic()

    private fun legacyColorsLookLikeDynamic() {
        val attrs = intArrayOf(
            R.attr.colorPrimary,
            R.attr.appBarBackgroundColor,
            com.google.android.material.R.attr.colorSurface,
            android.R.attr.colorBackground,
            android.R.attr.textColorPrimary,
        )
        val dynamic = attrs.map { color(Theme.DYNAMIC, it) }
        assertNotEquals(dynamic, attrs.map { color(Theme.RED, it) })
        DataStore.materialYou = true
        assertEquals(dynamic, attrs.map { color(Theme.RED, it) })
    }

    // The Appearance page removes the switch on the same check; opening it here trips Room's multi-instance service.
    @Test
    @Config(sdk = [30])
    fun belowAndroid12ThemesKeepTheirColorsAndDynamicIsPink() {
        DataStore.materialYou = true
        assertFalse(Theme.materialYou(Theme.NORD))
        assertFalse(Theme.materialYou(Theme.DYNAMIC))
        assertEquals(app.getColor(R.color.material_red_500), color(Theme.RED, R.attr.colorPrimary))
        assertEquals(app.getColor(R.color.nord_primary), color(Theme.NORD, R.attr.colorPrimary))
        assertEquals(app.getColor(R.color.material_pink_500), color(Theme.DYNAMIC, R.attr.colorPrimary))
        assertEquals(app.getColor(R.color.material_pink_500), color(Theme.DYNAMIC, R.attr.appBarBackgroundColor))
    }

    // Android 12 and 12L have dynamic color only on the makers the Material library lists.
    @Test
    @Config(sdk = [31])
    fun android12WithoutDynamicColorKeepsDynamicsNeutralChromeWithoutWallpaperAccents() {
        ShadowBuild.setManufacturer("unlisted")
        ShadowBuild.setBrand("unlisted")
        DataStore.materialYou = true
        assertFalse(Theme.materialYou(Theme.DYNAMIC))
        assertFalse(Theme.materialYou(Theme.NORD))
        assertEquals(app.getColor(R.color.material_pink_500), color(Theme.DYNAMIC, R.attr.colorPrimary))
        assertEquals(app.getColor(android.R.color.system_neutral1_10), color(Theme.DYNAMIC, R.attr.appBarBackgroundColor))
        assertEquals(app.getColor(R.color.nord_primary), color(Theme.NORD, R.attr.colorPrimary))
        assertEquals(app.getColor(R.color.material_red_500), color(Theme.RED, R.attr.colorPrimary))
    }
}
