package xyz.nekobyte.nekobox.utils

import android.app.Application
import android.os.Bundle
import android.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ui.SettingsPreferenceFragment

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

    // The Material You switch of the Appearance page shown in [controller]'s activity.
    private fun materialYouSwitch(controller: ActivityController<FragmentActivity>): SwitchPreference {
        val page = controller.get().supportFragmentManager.findFragmentById(android.R.id.content) as SettingsPreferenceFragment
        return page.findPreference(Key.MATERIAL_YOU)!!
    }

    /**
     * Off, then Dynamic, then Nord, as the theme picker does it: it saves the theme and recreates the screen, which
     * restores the page's saved state. The switch must come back off, and the setting must stay off.
     */
    @Test
    fun leavingDynamicKeepsTheSwitchOff() {
        DataStore.appTheme = Theme.DYNAMIC
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            controller.get().setTheme(R.style.Theme_NekoBox)
            val page = SettingsPreferenceFragment().apply {
                arguments = Bundle().apply { putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, "screen_appearance") }
            }
            controller.get().supportFragmentManager.beginTransaction().add(android.R.id.content, page).commitNow()
            val underDynamic = materialYouSwitch(controller)
            assertFalse(underDynamic.isChecked)
            assertFalse(underDynamic.isEnabled)
            assertEquals("no switch under Dynamic", 0, underDynamic.widgetLayoutResource)

            DataStore.appTheme = Theme.NORD
            controller.recreate()
            val underNord = materialYouSwitch(controller)
            assertFalse(underNord.isChecked)
            assertTrue(underNord.isEnabled)
            assertNotEquals(0, underNord.widgetLayoutResource)
            assertFalse(DataStore.materialYou)
            assertFalse(Theme.materialYou(Theme.NORD))
        } finally {
            controller.pause().stop().destroy()
        }
    }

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
