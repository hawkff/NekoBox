package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import org.junit.Test
import xyz.nekobyte.nekobox.utils.Theme

/** The Nebula screen with a config joined (its date fixed far ahead), and without one. */
class NebulaScreenshotTest : PaletteScreenshots("nebula", "Nebula") {
    @Composable
    override fun Content(padding: PaddingValues) = NebulaScreen(padding, true, INFO, {}, {})

    @Test
    fun noConfig() = shoot("none", Theme.DARK_HIGH_CONTRAST) { NebulaScreen(it, false, null, {}, {}) }

    private companion object {
        // 2100-01-01: the summary reads the same whenever the test runs.
        val INFO = NebulaInfo("laptop", "10.42.0.2/16", 4_102_444_800_000L, listOf("10.42.0.0/16", "192.168.50.0/24"))
    }
}
