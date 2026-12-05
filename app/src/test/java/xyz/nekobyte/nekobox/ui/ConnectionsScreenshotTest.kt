package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import org.junit.Test
import xyz.nekobyte.nekobox.utils.Theme

/** The Connections screen with live and closed connections, while the service is off, and with nothing reported. */
class ConnectionsScreenshotTest : PaletteScreenshots("connections", "Connections") {
    @Composable
    override fun Content(padding: PaddingValues) = ConnectionsScreen(padding, LIST, diagnostics = true, ruleMenu = null, {}, {}, { _, _ -> })

    @Test
    fun serviceOff() = shoot("off", Theme.DARK_HIGH_CONTRAST) { ConnectionsScreen(it, null, diagnostics = true, ruleMenu = null, {}, {}, { _, _ -> }) }

    @Test
    fun nothingReported() = shoot("none", Theme.DARK_HIGH_CONTRAST) { ConnectionsScreen(it, ConnectionList(emptyList(), unreadable = false), diagnostics = false, ruleMenu = null, {}, {}, { _, _ -> }) }

    private companion object {
        fun row(id: Long, destination: String, domain: String, summary: String, end: Long = 0L) = ConnectionRow(
            ConnectionEntry(id, 1_000 - id, end, "tcp", destination, domain, emptyList(), false, "com.example.app", 10_123, "", "proxy", "", 1024, 4096),
            domain.ifEmpty { destination },
            summary,
        )

        val LIST = ConnectionList(
            listOf(
                row(1, "93.184.216.34:443", "example.com", "Example · tcp · proxy · ↑\u00A01.0\u00A0kB ↓\u00A04.1\u00A0kB"),
                row(2, "198.51.100.7:443", "", "Example · udp · direct · ↑\u00A0512\u00A0B ↓\u00A02.0\u00A0kB"),
                row(3, "203.0.113.9:80", "old.example.org", "Example · tcp · proxy · ↑\u00A00\u00A0B ↓\u00A00\u00A0B · closed EOF", end = 2_000),
            ),
            unreadable = false,
        )
    }
}
