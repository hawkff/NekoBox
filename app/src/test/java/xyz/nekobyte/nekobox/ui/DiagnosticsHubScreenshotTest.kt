package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** The diagnostics hub, Tools' Network tab. */
class DiagnosticsHubScreenshotTest : PaletteScreenshots("diagnostics", "Tools") {
    @Composable
    override fun Content(padding: PaddingValues) = Box(Modifier.padding(padding)) { DiagnosticsHub {} }
}
