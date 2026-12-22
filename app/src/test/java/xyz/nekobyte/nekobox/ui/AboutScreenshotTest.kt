package xyz.nekobyte.nekobox.ui

import android.animation.ValueAnimator
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import org.junit.After
import org.junit.Before
import org.robolectric.util.ReflectionHelpers
import xyz.nekobyte.nekobox.NekoBox

/** About without plugins, background use not allowed. */
class AboutScreenshotTest : PaletteScreenshots("about", "About") {
    private val originalVersion = NekoBox.appVersionNameForDisplay

    @Before
    fun fixVersionAndCat() {
        // The edition is fixture data, just like the core version below.
        NekoBox.appVersionNameForDisplay = "2.1.2 DEBUG"
        // The cat's steam would keep the test clock running; with animations off it sits still, as on such a phone.
        animatorScale(0f)
    }

    @After
    fun tearDown() {
        NekoBox.appVersionNameForDisplay = originalVersion
        animatorScale(1f)
    }

    // ValueAnimator.setDurationScale is hidden; Robolectric runs the real class.
    private fun animatorScale(scale: Float) {
        ReflectionHelpers.callStaticMethod<Unit>(ValueAnimator::class.java, "setDurationScale", ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale))
    }

    @Composable
    override fun Content(padding: PaddingValues) = AboutScreen(padding, "sing-box 1.14.7 ·\u00A0go1.27.4", emptyList(), backgroundAllowed = false, {}, checkingUpdates = false, {}, {})
}
