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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import kotlin.math.roundToInt

/**
 * Live glass's band (glassBand) and the panes in it, drawn through the band's one layer, over content of one color: the
 * band shows the frost under the canvas, fading from the screen edge's tint to the solid part's and then out past it,
 * as the band's own layer masked with a gradient drew it; a pane in the band shows the frost under its own tint alone.
 * Over stripes, a pane in the band shows them bent at its rim and straight in its middle, at rest and pressed.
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

    @Test
    fun aPaneInTheBandBendsTheContentAtItsRimAtRestAndPressed() {
        assumeTrue("live glass runs from Android 13", Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        Glass.enabled = true
        // No blur: the frost is the content itself, so where the pane bends it shows.
        Glass.setStyle(context.resources, "${Glass.DEFAULT_OPACITY}", "0")
        val density = context.resources.displayMetrics.density
        // At least three pixels, so each stripe has pixels away from its edges.
        val stripe = maxOf(3, (2 * density).roundToInt())
        var press by mutableFloatStateOf(0f)
        var host: GlassHost? = null
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                val glass = rememberGlassHost()!!.also { host = it }
                val band = remember(glass) { glass.withBandPanes() }
                Box(Modifier.size(200.dp, 300.dp).testTag(ROOT)) {
                    // Upright stripes, whole pixels wide: the pane's rim bends them sideways.
                    Box(
                        Modifier.fillMaxSize().glassContent(glass, reach = 100.dp).drawBehind {
                            var x = 0
                            while (x < size.width) {
                                drawRect(stripeColor(x / stripe), Offset(x.toFloat(), 0f), Size(stripe.toFloat(), size.height))
                                x += stripe
                            }
                        },
                    )
                    Box(Modifier.fillMaxWidth().height(100.dp).glassBand(band, solid = 60.dp)) {
                        Box(Modifier.offset(20.dp, 6.dp).size(48.dp).glassPane(band, CircleShape) { press })
                    }
                }
            }
        }
        for (pressed in listOf(0f, 1f)) {
            press = pressed
            compose.waitForIdle()
            val shot = compose.onNodeWithTag(ROOT).captureToImage().asAndroidBitmap()
            // Swelled as pressed: its radius and bezel (glass_bezel, 14 dp) grow by a tenth.
            val swell = 1f + 0.1f * pressed
            val radius = 24 * density * swell
            val bezel = 14 * density * swell
            val centerX = 44 * density
            val y = (30 * density).toInt()
            fun stripeAt(x: Int) = (x / stripe) % 2
            // How each stripe shows through the pane: under its tint, and the press's light (NekoGlass's PRESS_DARK and
            // PRESS_LIGHT) while pressed.
            val glass = host!!
            val light = pressed * if (glass.dark) PRESS_DARK else PRESS_LIGHT
            val shown = (0..1).map { s -> over(over(stripeColor(s), glass.tint, glass.tint.alpha), Color.White, light) }
            val inside = (centerX - radius + bezel + 2 * density).toInt()..(centerX + radius - bezel - 2 * density).toInt()

            // Which stripe a pixel shows, when it shows one whole.
            fun shownStripe(x: Int): Int? {
                val actual = Color(shot.getPixel(x, y))
                return (0..1).firstOrNull { s -> distance(actual, shown[s]) * 255 <= 12f }
            }
            val middle = inside.mapNotNull { x -> shownStripe(x)?.let { it == stripeAt(x) } }
            assertTrue("pressed $pressed: too few readable pixels in the middle", middle.size >= 10)
            assertTrue("pressed $pressed: the pane's middle is bent", middle.all { it })
            // The bezel's outer part, clear of the rim's hairline: the content comes from further in.
            val rim = (2 * density).toInt()..(9 * density).toInt()
            val xs = rim.map { (centerX - radius + it).toInt() } + rim.map { (centerX + radius - it).toInt() }
            val bent = xs.count { x -> shownStripe(x).let { it != null && it != stripeAt(x) } }
            assertTrue("pressed $pressed: the rim shows the stripes unbent ($bent of ${xs.size} moved)", bent >= 4)
        }
    }

    private fun stripeColor(index: Int) = if (index % 2 == 0) STRIPE_A else STRIPE_B

    private fun distance(a: Color, b: Color) = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))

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
        val STRIPE_A = Color(0xFF202020)
        val STRIPE_B = Color(0xFFF0E000)

        // NekoGlass's band tints over frosted content (LIVE_BAND_EDGE, LIVE_BAND_SOLID).
        const val LIVE_EDGE = 0.62f
        const val LIVE_SOLID = 0.40f
        const val PRESS_DARK = 0x1F / 255f
        const val PRESS_LIGHT = 0x47 / 255f
    }
}
