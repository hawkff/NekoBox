package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable

/** Diagnostics: the network tests, the connections and the logs. */
class DiagnosticsHubScreenshotTest : PaletteScreenshots("diagnostics", "Diagnostics") {
    @Composable
    override fun Content(padding: PaddingValues) = DiagnosticsHub(padding, {}, {})
}
