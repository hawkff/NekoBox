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
import org.robolectric.annotation.Config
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

    /** The Material You switch of the Appearance page as it shows for the stored theme, or null when it is gone. */
    private fun appearanceSwitch(): SwitchPreference? {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = controller.get().apply { setTheme(R.style.Theme_NekoBox) }
        val fragment = SettingsPreferenceFragment().apply {
            arguments = Bundle().apply { putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, "screen_appearance") }
        }
        try {
            activity.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
            return fragment.findPreference(Key.MATERIAL_YOU)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun dynamicShowsTheSwitchOnWithoutSavingIt() {
        assertFalse(appearanceSwitch()!!.isChecked)

        DataStore.appTheme = Theme.DYNAMIC
        val underDynamic = appearanceSwitch()!!
        assertTrue(underDynamic.isChecked)
        assertFalse(underDynamic.isEnabled)
        assertFalse(DataStore.materialYou)

        DataStore.appTheme = Theme.NORD
        val underNord = appearanceSwitch()!!
        assertFalse(underNord.isChecked)
        assertTrue(underNord.isEnabled)
        assertFalse(DataStore.materialYou)
        assertFalse(Theme.materialYou(Theme.NORD))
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
    fun withoutDynamicColorThemesKeepTheirColors() {
        DataStore.materialYou = true
        assertFalse(Theme.materialYou(Theme.NORD))
        assertFalse(Theme.materialYou(Theme.DYNAMIC))
        assertEquals(app.getColor(R.color.material_red_500), color(Theme.RED, R.attr.colorPrimary))
        assertEquals(app.getColor(R.color.nord_primary), color(Theme.NORD, R.attr.colorPrimary))
    }
}
