package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import org.junit.Test
import xyz.nekobyte.nekobox.utils.Theme

/** The Tailscale screen with a node on its own control server with an exit node, one with the defaults, and none. */
class TailscaleScreenshotTest : PaletteScreenshots("tailscale", "Tailscale") {
    @Composable
    override fun Content(padding: PaddingValues) = TailscaleScreen(padding, CARDS) {}

    @Test
    fun noNodes() = shoot("empty", Theme.DARK_HIGH_CONTRAST) { TailscaleScreen(it, emptyList()) {} }

    private companion object {
        val CARDS = listOf(
            TailscaleCard(1L, 1L, "", "Office", "https://hs.example.net", "laptop"),
            TailscaleCard(2L, 1L, "", "Home lab", "controlplane.tailscale.com", ""),
        )
    }
}
