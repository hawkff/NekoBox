package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.graphics.Color
import android.os.Build
import android.view.View
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.widget.glass.Glass
import xyz.nekobyte.nekobox.widget.glass.GlassBackdropFrameLayout
import xyz.nekobyte.nekobox.widget.glass.GlassDrawable
import kotlin.math.abs

/** With liquid glass on, every drawer screen scrolls beneath its floating bars, as Home does, at every glass style. */
@RunWith(AndroidJUnit4::class)
class GlassScreensDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val resources = instrumentation.targetContext.resources
    private var savedGlass = false
    private var savedOpacity = "${Glass.DEFAULT_OPACITY}"
    private var savedBlur = "${Glass.DEFAULT_BLUR_DP}"

    // Live glass, the glass that copies and blurs the content behind it, runs from Android 13.
    private val live = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedGlass = DataStore.liquidGlass
        savedOpacity = DataStore.glassOpacity
        savedBlur = DataStore.glassBlur
        DataStore.liquidGlass = true
    }

    @After
    fun tearDown() {
        DataStore.liquidGlass = savedGlass
        DataStore.glassOpacity = savedOpacity
        DataStore.glassBlur = savedBlur
    }

    @Test
    fun everyDrawerScreenFloatsItsBarsAtEveryOpacity() {
        DataStore.glassBlur = "${Glass.DEFAULT_BLUR_DP}"
        val alphas = steps(R.array.glass_opacity_values).associate { opacity ->
            DataStore.glassOpacity = opacity
            opacity.toInt() to everyDrawerScreen("opacity $opacity")
        }
        // The bars' tint scales with the choice: half of the default at 25 %, double at 100 %.
        val standard = alphas.getValue(Glass.DEFAULT_OPACITY)
        for ((opacity, alpha) in alphas) {
            val expected = standard * opacity / Glass.DEFAULT_OPACITY
            assertTrue("opacity $opacity: alpha $alpha, expected about $expected", abs(alpha - expected) <= 2)
        }
    }

    @Test
    fun everyDrawerScreenFloatsItsBarsAtEveryBlur() {
        DataStore.glassOpacity = "${Glass.DEFAULT_OPACITY}"
        for (blur in steps(R.array.glass_blur_values)) {
            DataStore.glassBlur = blur
            everyDrawerScreen("blur $blur")
        }
    }

    /**
     * Content scrolls beneath the floating bars at every blur step. On Android 13+ live glass copies and frosts it
     * again as it moves, with the blur off too; older versions draw flat glass, which has nothing to redraw.
     */
    @Test
    fun scrollingBeneathTheBarsKeepsTheGlassDrawingAtEveryBlur() {
        DataStore.glassOpacity = "${Glass.DEFAULT_OPACITY}"
        for (blur in steps(R.array.glass_blur_values)) {
            DataStore.glassBlur = blur
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.displayFragmentWithId(R.id.nav_settings) }
                settle()
                // Protection, a page longer than a phone's screen.
                scenario.onActivity {
                    val settings = it.currentScreen() as SettingsFragment
                    val hub = settings.childFragmentManager.findFragmentById(R.id.settings) as PreferenceFragmentCompat
                    settings.onPreferenceStartFragment(hub, hub.findPreference<Preference>("screen_protection")!!)
                }
                settle()
                lateinit var scroller: View
                lateinit var bars: View
                lateinit var content: GlassBackdropFrameLayout
                var frostMade = 0L
                scenario.onActivity { activity ->
                    val settings = activity.currentScreen() as SettingsFragment
                    bars = settings.requireView().findViewById(R.id.glass_bars)
                    content = settings.requireView().findViewById(R.id.glass_content)
                    scroller = (settings.childFragmentManager.findFragmentById(R.id.settings) as PreferenceFragmentCompat).listView
                    assertTrue("blur $blur: the page does not scroll", scroller.canScrollVertically(1))
                    if (live) {
                        val frost = content.backdrop.frost
                        assertNotNull("blur $blur: live glass did not draw", frost)
                        frostMade = frost!!.made
                    }
                }
                val step = (24 * resources.displayMetrics.density).toInt()
                for (frame in 0 until 30) {
                    scenario.onActivity { scroller.scrollBy(0, step) }
                    Thread.sleep(16)
                }
                settle()
                scenario.onActivity {
                    assertTrue("blur $blur: the page did not scroll", scroller.canScrollVertically(-1))
                    assertTrue("blur $blur", bars.background is GlassDrawable)
                    // The frost was recorded again from the scrolled content, not left from the first frame.
                    if (live) assertTrue("blur $blur: the frost was not made again", content.backdrop.frost!!.made > frostMade)
                }
            }
        }
    }

    /** Opens every View drawer screen and checks it; returns the bars' tint alpha. About, in Compose, has AboutScreenDeviceTest. */
    private fun everyDrawerScreen(style: String): Int {
        val screens = listOf(R.id.nav_configuration, R.id.nav_group, R.id.nav_route, R.id.nav_settings, R.id.nav_logcat, R.id.nav_connections, R.id.nav_tools, R.id.nav_local_api)
        var tintAlpha = -1
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (screen in screens) {
                scenario.onActivity { it.displayFragmentWithId(screen) }
                settle()
                scenario.onActivity { activity ->
                    val name = "$style, ${activity.resources.getResourceEntryName(screen)}"
                    val fragment = activity.currentScreen()!!
                    val root = fragment.requireView()
                    val bars = root.findViewById<View>(R.id.glass_bars)
                    val content = root.findViewById<View>(R.id.glass_content)
                    val glass = bars.background
                    assertTrue(name, glass is GlassDrawable)
                    val alpha = Color.alpha((glass as GlassDrawable).tintColor)
                    if (tintAlpha == -1) tintAlpha = alpha
                    assertEquals(name, tintAlpha, alpha)
                    // The content fills the screen, from the top, beneath the bars.
                    assertEquals(name, 0, content.top)
                    val fade = activity.resources.getDimensionPixelSize(R.dimen.glass_edge_fade)
                    assertEquals(name, bars.height - fade, fragment.glassInset)
                    // Its lists start below the bars and scroll up beneath them; the log opens at its end.
                    val pages = fragment.childFragmentManager.fragments.mapNotNull { it.view }
                    val scrollers = (listOf(content) + pages).flatMap { Glass.verticalScrollers(it) }.distinct()
                    assertFalse(name, scrollers.isEmpty())
                    for (scroller in scrollers) {
                        assertTrue("$name: ${scroller.javaClass.simpleName}", scroller.paddingTop >= fragment.glassInset)
                        if (screen != R.id.nav_logcat) assertFalse("$name opens scrolled", scroller.canScrollVertically(-1))
                    }
                    if (live) assertNotNull("$name: live glass did not draw", (content as GlassBackdropFrameLayout).backdrop.frost)
                }
            }
        }
        return tintAlpha
    }

    private fun steps(values: Int) = resources.getStringArray(values).toList()

    private fun settle() {
        instrumentation.waitForIdleSync()
        Thread.sleep(1500)
    }
}
