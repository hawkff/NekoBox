package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.AnnotatedString
import org.junit.Test
import xyz.nekobyte.nekobox.utils.Theme

/** The Logs screen with core lines in their ANSI colors and plain lines, and with nothing logged. */
class LogScreenshotTest : PaletteScreenshots("logs", "Logs") {
    @Composable
    override fun Content(padding: PaddingValues) = LogScreen(padding, LOG, 1)

    @Test
    fun nothingLogged() = shoot("empty", Theme.DARK_HIGH_CONTRAST) { LogScreen(it, AnnotatedString(""), 0) }

    private companion object {
        const val ESC = "\u001B"
        val LOG = logText(
            (1..6).joinToString("\n") { i ->
                "+0000 2026-12-05 10:00:0$i $ESC[36mINFO$ESC[0m [$ESC[38;5;${100 + i}m${1000 + i}$ESC[0m 0ms] inbound/tun[tun-in]: inbound connection to example.com:443"
            } + "\n$ESC[33mWARN$ESC[0m dns: exchange failed for example.org\n$ESC[31mERROR$ESC[0m outbound/vless[proxy]: dial tcp 192.0.2.1:443: i/o timeout\nplain line without a color",
        )
    }
}
