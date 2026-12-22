package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import org.junit.Test
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsHistoryCounts
import xyz.nekobyte.nekobox.dns.DnsHistoryEntry
import xyz.nekobyte.nekobox.firewall.FirewallEvent
import xyz.nekobyte.nekobox.ui.dns.HistoryFilter
import xyz.nekobyte.nekobox.ui.dns.HistoryList
import xyz.nekobyte.nekobox.ui.dns.HistoryRequest
import xyz.nekobyte.nekobox.utils.Theme
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

/** The blocked queries over a day of traffic, the blocked connections, and the cards that lead to them. */
class HistoryScreenshotTest : PaletteScreenshots("history", "Saved queries") {
    private var firewall = false

    @Composable
    override fun Content(padding: PaddingValues) = Box(Modifier.padding(padding)) { HistoryList(DAY, HistoryRequest(HistoryFilter.BLOCKED), null, NOW) {} }

    // The rows are filtered off the main thread.
    override fun awaitContent() = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText(if (firewall) "metrics.example.net" else "ads.example.com")).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun blockedConnections() {
        firewall = true
        shoot("connections", Theme.DARK_HIGH_CONTRAST) { padding -> Box(Modifier.padding(padding)) { FirewallHistoryList(DENIALS, null, { _, _ -> }, false, NOW) {} } }
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        val DOMAINS = listOf("ads.example.com", "metrics.example.net", "tracker.example.org", "telemetry.example.com")

        // Quiet at night, busy by day; every third query blocked.
        val DAY = Random(3).let { random ->
            val times = (0 until 48).flatMap { slot -> List((4 + 26 * sin((slot % 48) / 48.0 * PI) * random.nextDouble()).toInt()) { NOW - slot * 1_800_000L - it * 1000L } }
            DnsHistory.Snapshot(
                DnsHistoryCounts(times.size.toLong(), times.size / 3L),
                24,
                times.mapIndexed { i, time -> DnsHistoryEntry(time, DOMAINS[i % 4], if (i % 2 == 0) "A" else "HTTPS", 10_123, i % 3 == 0, if (i % 3 == 0) "deny" else "", "", "com.example.app", rowId = 5000L - i) },
                emptyMap(),
            )
        }
        val DENIALS = DAY.entries.mapIndexed { i, it -> FirewallEvent(it.time, 10_123, "com.example.app", "192.0.2.7", DOMAINS[(i + 1) % 4], 443, "tcp", listOf("app", "wifi", "background", "udp")[i % 4], it.rowId) }
    }
}
