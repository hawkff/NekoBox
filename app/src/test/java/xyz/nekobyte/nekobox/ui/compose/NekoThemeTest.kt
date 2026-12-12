package xyz.nekobyte.nekobox.ui.compose

import android.app.Application
import android.graphics.Color
import android.view.ContextThemeWrapper
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.utils.Theme
import com.google.android.material.R as MaterialR

/** Compose screens take every color from the theme Theme.apply layers, so they match the View screens in any palette. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NekoThemeTest {
    @Before
    fun setup() {
        ConfigBuilderTestEnv.reset()
        DataStore.materialYou = false
        DataStore.liquidGlass = false
    }

    private fun themed(theme: Int) = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_NekoBox).also { Theme.apply(it, theme) }

    private fun assertMatches(theme: Int) {
        val context = themed(theme)
        val scheme = colorSchemeOf(context)
        // The roles the View screens draw with; About's secondary text is textColorSecondary in Views.
        val roles = listOf(
            Triple("primary", scheme.primary, R.attr.colorPrimary),
            Triple("background", scheme.background, android.R.attr.colorBackground),
            Triple("surface", scheme.surface, MaterialR.attr.colorSurface),
            Triple("onSurface", scheme.onSurface, MaterialR.attr.colorOnSurface),
            Triple("onSurfaceVariant", scheme.onSurfaceVariant, android.R.attr.textColorSecondary),
            Triple("secondaryContainer", scheme.secondaryContainer, MaterialR.attr.colorSecondaryContainer),
            Triple("surfaceContainerHigh", scheme.surfaceContainerHigh, MaterialR.attr.colorSurfaceContainerHigh),
            Triple("error", scheme.error, R.attr.colorError),
        )
        for ((role, color, attr) in roles) assertEquals("theme $theme $role", context.getColorAttr(attr), color.toArgb())
    }

    @Test
    fun everyPaletteByDay() = (Theme.DYNAMIC..Theme.LAST).forEach(::assertMatches)

    @Test
    @Config(qualifiers = "night")
    fun everyPaletteAtNight() = (Theme.DYNAMIC..Theme.LAST).forEach(::assertMatches)

    @Test
    @Config(qualifiers = "night")
    fun everyPaletteWithMaterialYou() {
        DataStore.materialYou = true
        (Theme.DYNAMIC..Theme.LAST).forEach(::assertMatches)
    }

    @Test
    @Config(sdk = [30])
    fun everyPaletteWithoutDynamicColor() {
        DataStore.materialYou = true
        (Theme.DYNAMIC..Theme.LAST).forEach(::assertMatches)
    }

    @Test
    @Config(qualifiers = "night")
    fun amoledStaysBlackAndItsRaisedSurfacesKeepTheirTone() {
        val scheme = colorSchemeOf(themed(Theme.AMOLED))
        assertEquals(Color.BLACK, scheme.background.toArgb())
        assertEquals(Color.BLACK, scheme.surface.toArgb())
        // No elevation tint: a raised surface keeps the palette's own step above black.
        assertEquals(Color.TRANSPARENT, scheme.surfaceTint.toArgb())
    }
}
