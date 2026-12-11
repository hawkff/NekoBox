package xyz.nekobyte.nekobox.ui.compose

import android.app.Application
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.widget.glass.Glass

/** Compose glass follows the same settings and tiers as the View glass: live from Android 13, flat below, off when off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class NekoGlassTest {
    @get:Rule
    val compose = createComposeRule()

    @After
    fun tearDown() {
        Glass.enabled = false
        Glass.setStyle(RuntimeEnvironment.getApplication().resources, "${Glass.DEFAULT_OPACITY}", "${Glass.DEFAULT_BLUR_DP}")
    }

    private fun host(enabled: Boolean, blur: String = "12", live: Boolean = true): GlassHost? {
        Glass.enabled = enabled
        Glass.setStyle(RuntimeEnvironment.getApplication().resources, "50", blur)
        var host: GlassHost? = null
        compose.setContent { host = rememberGlassHost(live) }
        compose.waitForIdle()
        return host
    }

    @Test
    fun offDrawsNoGlass() = assertNull(host(enabled = false))

    @Test
    fun android13RecordsTheContentWithTheChosenBlur() {
        val glass = host(enabled = true, blur = "20")!!
        assertTrue(glass.live)
        assertEquals(20.dp, glass.blur)
    }

    // The band and the panes share one copy of the content: a quarter of its size when blurred, whole when not.
    @Test
    fun blurredGlassFrostsAQuarterSizedCopy() = assertEquals(0.25f, host(enabled = true, blur = "12")!!.frost!!.resolution)

    @Test
    fun glassWithoutBlurKeepsTheCopyWhole() = assertEquals(1f, host(enabled = true, blur = "0")!!.frost!!.resolution)

    // One frost for every glass of the window: the top band's strip, the bottom from the connect button down, all of
    // it while the drawer is out.
    @Test
    fun theFrostCoversWhatTheGlassReaches() {
        assertEquals(listOf(0f to 300f), frostParts(2000f, 300f, Float.POSITIVE_INFINITY, whole = false))
        assertEquals(listOf(0f to 300f, 1700f to 2000f), frostParts(2000f, 300f, 1700f, whole = false))
        assertEquals(listOf(0f to 2000f), frostParts(2000f, 300f, 1700f, whole = true))
        // The bottom slid out of the content covers nothing; a band past the content stops at its end.
        assertEquals(listOf(0f to 2000f), frostParts(2000f, 2500f, 2100f, whole = false))
    }

    @Test
    @Config(sdk = [31])
    fun android12DrawsFlatGlass() = assertFalse(host(enabled = true)!!.live)

    // A screen of its own window keeps the flat look its View bar had.
    @Test
    fun aScreenAskingForFlatGlassRecordsNothingOnAndroid13() = assertFalse(host(enabled = true, live = false)!!.live)
}
