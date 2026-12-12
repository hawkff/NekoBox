package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.graphics.asAndroidBitmap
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

/** With liquid glass on, the drawer's screens scroll beneath the window's floating glass, and only the screen on show records it. */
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
                            compose.awaitOrb()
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

    private fun steps(values: Int) = resources.getStringArray(values).toList()

    private fun settle() {
        // The rule's clock drives Compose: the shell shows a screen once it has caught up.
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        Thread.sleep(1500)
    }
}
