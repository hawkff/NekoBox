package xyz.nekobyte.nekobox.widget.glass

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.CheckedTextView
import android.widget.FrameLayout
import androidx.appcompat.widget.ActionMenuView
import androidx.appcompat.widget.Toolbar
import androidx.core.graphics.ColorUtils
import androidx.core.view.children
import androidx.fragment.app.FragmentActivity
import androidx.preference.PreferenceFragmentCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.ChoicePreference
import xyz.nekobyte.nekobox.ui.SettingsPreferenceFragment
import xyz.nekobyte.nekobox.utils.Theme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GlassTest {

    @Test
    fun glassKeepsItsTextReadableOverAnyContent() {
        // Light text on a dark bar: the worst content behind is white.
        val dark = glassAlpha(Color.BLACK, Color.WHITE)
        assertTrue(ColorUtils.calculateContrast(Color.WHITE, ColorUtils.blendARGB(Color.WHITE, Color.BLACK, dark)) >= 4.5)
        // And no more opaque than that needs.
        assertTrue(ColorUtils.calculateContrast(Color.WHITE, ColorUtils.blendARGB(Color.WHITE, Color.BLACK, dark - 0.02f)) < 4.5)
        // Dark text on a light bar: the worst content behind is black.
        val light = glassAlpha(Color.WHITE, Color.BLACK)
        assertTrue(ColorUtils.calculateContrast(Color.BLACK, ColorUtils.blendARGB(Color.BLACK, Color.WHITE, light)) >= 4.5)
    }

    @Test
    fun aPaletteKeepsItsOwnTextReadable() {
        // Catppuccin's bar with its mauve selected tab and subtext unselected tabs, over white content:
        // mid-tone text lighter than the bar needs the bar dark enough, not a fixed white-text alpha.
        val bar = 0xFF1E1E2E.toInt()
        for ((text, target) in listOf(Color.WHITE to 4.5, 0xFFCBA6F7.toInt() to 3.0, 0xFFBAC2DE.toInt() to 3.0)) {
            val alpha = glassAlpha(bar, text, target = target)
            assertTrue(ColorUtils.calculateContrast(text, ColorUtils.blendARGB(Color.WHITE, bar, alpha)) >= target)
        }
        // Translucent labels count as composited over the glass: 60% white tabs on indigo.
        val indigo = 0xFF3F51B5.toInt()
        val faded = 0x99FFFFFF.toInt()
        assertTrue(ColorUtils.calculateContrast(faded, ColorUtils.blendARGB(Color.WHITE, indigo, glassAlpha(indigo, faded, target = 3.0))) >= 3.0)
    }

    @Test
    fun aPaletteThatMissesTheTargetStaysNearlyOpaque() {
        // White on Material pink 500 stays under 4.5:1 even when opaque.
        assertEquals(0.92f, glassAlpha(0xFFE91E63.toInt(), Color.WHITE), 0f)
    }

    @Test
    fun toolbarButtonsFloatAsACircleAndACapsule() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = FrameLayout(ContextThemeWrapper(activity, R.style.Theme_NekoBox))
        val toolbar = Toolbar(host.context)
        host.addView(toolbar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        toolbar.navigationIcon = ColorDrawable(Color.WHITE)
        repeat(2) { toolbar.menu.add("action $it").setIcon(ColorDrawable(Color.WHITE)).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS) }
        activity.setContentView(host)
        fun lay(): GlassLayout {
            host.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY))
            host.layout(0, 0, 1080, 400)
            return GlassLayout().also { with(Glass) { it.toolbarPanes(host, toolbar) } }
        }

        val layout = lay()
        assertEquals(2, layout.count)
        val button = layout.panes[0]
        assertEquals(button.rect.width(), button.rect.height(), 0.01f)
        assertEquals(button.rect.width() / 2, button.radius, 0.01f)
        val actions = layout.panes[1]
        assertTrue(actions.anchor is ActionMenuView)
        assertEquals(actions.rect.height() / 2, actions.radius, 0.01f)
        // One capsule holds both actions.
        assertTrue(actions.rect.width() > 1.5f * actions.rect.height())
        assertTrue(button.rect.right < actions.rect.left)

        // A button that is gone gets no pane.
        toolbar.navigationIcon = null
        assertEquals(1, lay().count)
    }

    @Test
    fun theCanvasIsThePalettesOwnColor() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        fun canvas(palette: Int) = Glass.canvasColor(ContextThemeWrapper(activity, R.style.Theme_NekoBox).apply { theme.applyStyle(palette, true) })
        assertEquals(Color.BLACK, canvas(R.style.ThemeOverlay_NekoBox_Palette_DarkHighContrast))
        assertEquals(0xFF1E1E2E.toInt(), canvas(R.style.ThemeOverlay_NekoBox_Palette_Catppuccin))
        assertEquals(Color.BLACK, canvas(R.style.ThemeOverlay_NekoBox_Palette_Amoled))
    }

    @Test
    fun opacityScalesTheTunedTint() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        fun alpha(palette: Int, percent: Int): Int {
            Glass.setStyle(activity.resources, "$percent", "${Glass.DEFAULT_BLUR_DP}")
            return Color.alpha(Glass.tint(ContextThemeWrapper(activity, R.style.Theme_NekoBox).apply { theme.applyStyle(palette, true) }))
        }
        try {
            // A dark surface takes 0.24 as tuned at the default, half of it at the clearest choice and double at the densest.
            val amoled = R.style.ThemeOverlay_NekoBox_Palette_Amoled
            assertEquals((0.24f * 255).toInt(), alpha(amoled, 50))
            assertEquals((0.24f * 0.5f * 255).toInt(), alpha(amoled, 25))
            assertEquals((0.24f * 1.5f * 255).toInt(), alpha(amoled, 75))
            assertEquals((0.24f * 2 * 255).toInt(), alpha(amoled, 100))
            assertTrue(alpha(R.style.ThemeOverlay_NekoBox_Palette_Pink, 100) < 0xFF)
        } finally {
            Glass.setStyle(activity.resources, "${Glass.DEFAULT_OPACITY}", "${Glass.DEFAULT_BLUR_DP}")
        }
    }

    @Test
    fun aPickerShowsTheDefaultForAStoredValueItDoesNotOfferAndSavesItOnlyWhenPicked() {
        // Robolectric hands Room's invalidation service connection a null binder.
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
        // The pickers follow the Liquid glass switch.
        DataStore.liquidGlass = true
        DataStore.glassOpacity = "025"
        DataStore.glassBlur = "+0"
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            controller.get().setTheme(R.style.Theme_NekoBox)
            val page = SettingsPreferenceFragment().apply {
                arguments = Bundle().apply { putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, "screen_appearance") }
            }
            controller.get().supportFragmentManager.beginTransaction().add(android.R.id.content, page).commitNow()
            val opacity = page.findPreference<ChoicePreference>(Key.GLASS_OPACITY)!!
            val blur = page.findPreference<ChoicePreference>(Key.GLASS_BLUR)!!
            assertEquals("50", opacity.value)
            assertEquals(controller.get().getString(R.string.glass_opacity_standard), opacity.summary.toString())
            assertEquals("12", blur.value)
            assertEquals(controller.get().getString(R.string.glass_blur_standard), blur.summary.toString())
            // Opening the page writes nothing.
            assertEquals("025", DataStore.glassOpacity)
            assertEquals("+0", DataStore.glassBlur)
            // Picking the row shown, Standard, saves it over the stored value; the blur, not picked, stays.
            opacity.performClick()
            val rows = descendants(ShadowDialog.getLatestDialog().window!!.decorView).filterIsInstance<CheckedTextView>()
            rows.single { it.text.toString() == controller.get().getString(R.string.glass_opacity_standard) }.performClick()
            assertEquals("50", DataStore.glassOpacity)
            assertEquals("+0", DataStore.glassBlur)
        } finally {
            controller.pause().stop().destroy()
            DataStore.liquidGlass = false
            DataStore.glassOpacity = "${Glass.DEFAULT_OPACITY}"
            DataStore.glassBlur = "${Glass.DEFAULT_BLUR_DP}"
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) + ((view as? ViewGroup)?.children?.flatMap { descendants(it) }?.toList() ?: emptyList())

    @Test
    fun theStyleChoicesReadAsTheirDefaultsUnlessThePickersOfferThem() {
        ConfigBuilderTestEnv.reset()
        val app = RuntimeEnvironment.getApplication()
        fun read(): Pair<Float, Int> {
            Theme.apply(ContextThemeWrapper(app, R.style.Theme_NekoBox))
            return Glass.opacity to Glass.blurDp
        }
        fun store(opacity: String, blur: String): Pair<Float, Int> {
            DataStore.configurationStore.putString(Key.GLASS_OPACITY, opacity)
            DataStore.configurationStore.putString(Key.GLASS_BLUR, blur)
            return read()
        }
        try {
            // An install or backup from before the choices: today's look.
            assertEquals(1f to 12, read())
            assertEquals(0.5f to 0, store("25", "0"))
            assertEquals(1.5f to 6, store("75", "6"))
            assertEquals(2f to 20, store("100", "20"))
            // Values no picker offers, as from an edited backup, even ones that parse as an offered number.
            assertEquals(1f to 12, store("33", "13"))
            assertEquals(1f to 12, store("dense", ""))
            assertEquals(1f to 12, store("025", "00"))
            assertEquals(1f to 12, store("+50", "+0"))
            assertEquals(1f to 12, store("00", "012"))
        } finally {
            store("${Glass.DEFAULT_OPACITY}", "${Glass.DEFAULT_BLUR_DP}")
        }
    }
}
