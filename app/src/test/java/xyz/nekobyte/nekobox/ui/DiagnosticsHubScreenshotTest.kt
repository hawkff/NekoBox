package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import xyz.nekobyte.nekobox.ui.compose.HorizonCard

/** Diagnostics: the network tests, the connections and the logs. */
class DiagnosticsHubScreenshotTest : PaletteScreenshots("diagnostics", "Diagnostics") {
    @Composable
    override fun Content(padding: PaddingValues) = DiagnosticsHub(padding, {}, {}) {
        HorizonCard("Blocked queries", "Blocked 1284 of 4120 queries", 0.31f, {})
        HorizonCard("Blocked connections", "What the firewall stopped in the last 24 hours.", null, {})
    }
}
