package xyz.nekobyte.nekobox.ui

import android.graphics.Bitmap
import android.os.Build
import android.view.ContextThemeWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.GlassHost
import xyz.nekobyte.nekobox.ui.compose.glassBand
import xyz.nekobyte.nekobox.ui.compose.glassContent
import xyz.nekobyte.nekobox.ui.compose.glassPane
import xyz.nekobyte.nekobox.ui.compose.rememberGlassHost
import xyz.nekobyte.nekobox.widget.glass.Glass
import kotlin.math.abs

/**
 * Live glass's band (glassBand) and the panes in it, drawn through the band's one layer, over content of one color: the
 * band shows the frost under the canvas, fading from the screen edge's tint to the solid part's and then out past it,
 * as the band's own layer masked with a gradient drew it; a pane in the band shows the frost under its own tint alone.
 */
@RunWith(AndroidJUnit4::class)
class GlassBandDeviceTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ContextThemeWrapper(InstrumentationRegistry.getInstrumentation().targetContext, R.style.Theme_NekoBox)

    @After
    fun tearDown() {
        Glass.enabled = false
        Glass.setStyle(context.resources, "${Glass.DEFAULT_OPACITY}", "${Glass.DEFAULT_BLUR_DP}")
    }

    @Test
    fun theBandFadesOutAndItsPanesShowTheFrostUnderTheirOwnTint() {
        assumeTrue("live glass runs from Android 13", Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        Glass.enabled = true
        Glass.setStyle(context.resources, "${Glass.DEFAULT_OPACITY}", "${Glass.DEFAULT_BLUR_DP}")
        var host: GlassHost? = null
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                val glass = rememberGlassHost()!!.also { host = it }
                val band = remember(glass) { glass.withBandPanes() }
                Box(Modifier.size(200.dp, 300.dp).testTag(ROOT)) {
                    Box(Modifier.fillMaxSize().glassContent(glass, reach = 100.dp).background(CONTENT))
                    Box(Modifier.fillMaxWidth().height(100.dp).glassBand(band, solid = 60.dp)) {
                        Box(Modifier.offset(20.dp, 6.dp).size(48.dp).glassPane(band, CircleShape) { 0f })
                    }
                }
            }
        }
        compose.waitForIdle()
        val glass = host!!
        val shot = compose.onNodeWithTag(ROOT).captureToImage().asAndroidBitmap()
        val density = context.resources.displayMetrics.density
        val solid = 60 * density
        val height = 100 * density
        val x = (150 * density).toInt()

        // The canvas's alpha over the frost, from the screen edge to the end of the solid part, then that of the solid part.
        fun tint(y: Float) = if (y < solid) LIVE_EDGE + (LIVE_SOLID - LIVE_EDGE) * y / solid else LIVE_SOLID
        fun band(y: Int): Color {
            val center = y + 0.5f
            val shown = if (center < solid) 1f else 1f - (center - solid) / (height - solid)
            return over(over(CONTENT, glass.canvas, tint(center)), CONTENT, 1f - shown)
        }
        for (y in listOf(1, (solid / 2).toInt(), (solid + 2).toInt(), ((solid + height) / 2).toInt(), (height - 2).toInt())) {
            assertNear("band at y $y", band(y), shot, x, y)
        }
        assertNear("below the band", CONTENT, shot, x, (150 * density).toInt())
        // The pane's middle: the frost (the content's color) under the pane's tint, not the band's.
        assertNear("the pane", over(CONTENT, glass.tint, glass.tint.alpha), shot, (44 * density).toInt(), (30 * density).toInt())
    }

    // [color] at [alpha] over [under], both opaque.
    private fun over(under: Color, color: Color, alpha: Float) = Color(
        under.red + (color.red - under.red) * alpha,
        under.green + (color.green - under.green) * alpha,
        under.blue + (color.blue - under.blue) * alpha,
    )

    private fun assertNear(what: String, expected: Color, shot: Bitmap, x: Int, y: Int) {
        val actual = Color(shot.getPixel(x, y))
        val off = maxOf(abs(actual.red - expected.red), abs(actual.green - expected.green), abs(actual.blue - expected.blue)) * 255
        assertTrue("$what: $actual, expected $expected", off <= 4f)
    }

    private companion object {
        const val ROOT = "glass_band_root"
        val CONTENT = Color(0xFF3366CC)

        // NekoGlass's band tints over frosted content (LIVE_BAND_EDGE, LIVE_BAND_SOLID).
        const val LIVE_EDGE = 0.62f
        const val LIVE_SOLID = 0.40f
    }
}
