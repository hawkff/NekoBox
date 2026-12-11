package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.view.View
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.compose.GLASS_BAR
import xyz.nekobyte.nekobox.widget.glass.Glass
import xyz.nekobyte.nekobox.widget.glass.GlassBackdropFrameLayout
import xyz.nekobyte.nekobox.widget.glass.GlassDrawable
import kotlin.math.abs

/** With liquid glass on, every drawer screen scrolls beneath its floating bars, as Home does, at every glass style. */
@RunWith(AndroidJUnit4::class)
class GlassScreensDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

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
     * A Settings page scrolls beneath the floating glass bar at every blur step, the bar staying. On Android 13+ the
     * bar's band shows the page as it moved, with the blur off too: the page records the window's glass, the one frost
     * the bar, the connect button and the stats bar show, which follows the page as it moves.
     */
    @Test
    fun scrollingBeneathTheBarsKeepsTheGlassDrawingAtEveryBlur() {
        DataStore.glassOpacity = "${Glass.DEFAULT_OPACITY}"
        val savedBottomBar = DataStore.showBottomBar
        DataStore.showBottomBar = true
        val killSwitch = hasText(instrumentation.targetContext.getString(R.string.kill_switch))
        try {
            for (blur in steps(R.array.glass_blur_values)) {
                DataStore.glassBlur = blur
                GlassRecordings().use { recordings ->
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        scenario.onActivity { it.show(Destination.Settings) }
                        compose.onNodeWithText(instrumentation.targetContext.getString(R.string.settings_protection)).performClick()
                        compose.waitForIdle()
                        // The page fills the screen from the top; its first row starts below the bar.
                        assertEquals("blur $blur", 0f, compose.onNodeWithTag(SETTINGS_LIST).fetchSemanticsNode().boundsInWindow.top)
                        val bar = compose.onNodeWithTag(GLASS_BAR).fetchSemanticsNode().boundsInWindow
                        val before = compose.onNode(killSwitch).fetchSemanticsNode().boundsInWindow.top
                        // The bar's band ends in a fade the content shows through.
                        val fade = resources.getDimension(R.dimen.glass_edge_fade)
                        assertTrue("blur $blur: the first row at $before starts under the bar ending at ${bar.bottom}", before >= bar.bottom - fade)
                        // Above its fade the band covers the page: what shows there is only its frosted copy.
                        val frosted = { compose.onNodeWithTag(GLASS_BAR).captureToImage().asAndroidBitmap().let { Bitmap.createBitmap(it, 0, 0, it.width, it.height - fade.toInt()) } }
                        val band = if (live) frosted() else null
                        compose.onNodeWithTag(SETTINGS_LIST).performTouchInput { swipeUp() }
                        compose.waitForIdle()
                        instrumentation.waitForIdleSync()
                        if (band != null) assertFalse("blur $blur: the band still shows the page as it was", band.sameAs(frosted()))
                        val after = compose.onAllNodes(killSwitch).fetchSemanticsNodes().firstOrNull()?.boundsInWindow?.top
                        assertTrue("blur $blur: the page did not scroll ($before, $after)", after == null || after < before)
                        compose.onNodeWithTag(GLASS_BAR).assertIsDisplayed()
                        if (live) {
                            scenario.onActivity {
                                val frost = it.shellGlass?.frost
                                assertNotNull("blur $blur: live glass did not draw", frost)
                                assertTrue("blur $blur: Settings did not record it", recordings[Destination.Settings] > 0L)
                                // The connect button shows over Settings: the frost reaches down to it too.
                                assertTrue("blur $blur: the frost does not reach the connect button", frost!!.bottomFrom.isFinite())
                            }
                        }
                    }
                }
            }
        } finally {
            DataStore.showBottomBar = savedBottomBar
        }
    }

    /** A screen on its way out, still drawn while the next one comes in, never records the window's glass. */
    @Test
    fun aScreenOnItsWayOutNeverRecordsTheGlass() {
        if (!live) return
        DataStore.glassBlur = "${Glass.DEFAULT_BLUR_DP}"
        GlassRecordings().use { recordings ->
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for ((from, to) in listOf(Destination.Settings to Destination.About, Destination.Diagnostics to Destination.Logs, Destination.Logs to Destination.Diagnostics)) {
                    scenario.onActivity { it.show(from) }
                    settle()
                    var before = 0L
                    var drawn = 0L
                    scenario.onActivity {
                        before = recordings[from]
                        drawn = recordings.total
                        if (to == from.parent) it.pop() else it.show(to)
                    }
                    settle()
                    assertTrue("$from -> $to: nothing drew", recordings.total > drawn)
                    assertEquals("$from recorded on its way out to $to", before, recordings[from])
                    assertTrue("$to did not record", recordings[to] > 0L)
                }
            }
        }
    }

    /**
     * The drawer over a View screen (Local API) frosts its content without its bars, as over a Compose screen: with the
     * blur off the frost is sharp, and where the screen's toolbar is, it holds only the canvas over the content's empty
     * top.
     */
    @Test
    fun theDrawerOverAViewScreenFrostsItsContentWithoutItsBars() {
        if (!live) return
        DataStore.glassBlur = "0"
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            scenario.onActivity { it.show(Destination.LocalApi) }
            settle()
            scenario.onActivity { it.openDrawer() }
            settle()
            var toolbar = 0..0
            lateinit var layer: GraphicsLayer
            scenario.onActivity {
                val frost = it.shellGlass!!.frost!!
                layer = frost.frost
                val screen = it.currentScreen()!!
                val at = IntArray(2).also { place -> screen.toolbar.getLocationInWindow(place) }[1] - frost.origin!!.y.toInt()
                toolbar = at until at + screen.toolbar.height
            }
            // Read back as a hardware bitmap: copied to read its pixels.
            val copy = runBlocking(Dispatchers.Main) { layer.toImageBitmap() }.asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
            val canvas = copy.getPixel(copy.width / 2, toolbar.first)
            var differing = 0
            for (y in toolbar) for (x in 0 until copy.width) if (copy.getPixel(x, y) != canvas) differing++
            assertTrue("$differing of ${toolbar.count() * copy.width} pixels where the toolbar is differ from the canvas", differing < toolbar.count() * copy.width / 100)
        }
    }

    /**
     * Opens every View drawer screen and checks it; returns the bars' tint alpha. The screens in Compose have their own
     * device tests and the test above.
     */
    private fun everyDrawerScreen(style: String): Int {
        val screens = listOf(Destination.LocalApi)
        var tintAlpha = -1
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (screen in screens) {
                scenario.onActivity { it.show(screen) }
                settle()
                scenario.onActivity { activity ->
                    val name = "$style, $screen"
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
                    // Its lists start below the bars and scroll up beneath them.
                    val pages = fragment.childFragmentManager.fragments.mapNotNull { it.view }
                    val scrollers = (listOf(content) + pages).flatMap { Glass.verticalScrollers(it) }.distinct()
                    assertFalse(name, scrollers.isEmpty())
                    for (scroller in scrollers) {
                        assertTrue("$name: ${scroller.javaClass.simpleName}", scroller.paddingTop >= fragment.glassInset)
                        assertFalse("$name opens scrolled", scroller.canScrollVertically(-1))
                    }
                    if (live) assertNotNull("$name: live glass did not draw", (content as GlassBackdropFrameLayout).backdrop.frost)
                }
            }
        }
        return tintAlpha
    }

    private fun steps(values: Int) = resources.getStringArray(values).toList()

    private fun settle() {
        // The rule's clock drives Compose: the shell shows a screen once it has caught up.
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        Thread.sleep(1500)
    }
}
