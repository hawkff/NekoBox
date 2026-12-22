package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.HorizonCard
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.Plate
import xyz.nekobyte.nekobox.ui.dns.DnsActivityCard
import xyz.nekobyte.nekobox.ui.dns.rememberDnsActivity

/** Diagnostics: the tests of the network, each on its screen, and the live connections and the logs, pushed on this one. */
class DiagnosticsFragment : ComposeToolbarFragment() {
    override val title = R.string.diagnostics

    @Composable
    override fun Screen(bottomRoom: Dp) = NekoScaffold(stringResource(title), ::openDrawer, bottomRoom) { padding ->
        val activity = rememberDnsActivity()
        val counts = activity.snapshot?.counts
        val summary = if (counts == null || counts.total == 0L) stringResource(R.string.dns_history_none) else stringResource(R.string.dns_history_counts, counts.blocked, counts.total)
        val show = (requireActivity() as MainActivity)::show
        DiagnosticsHub(padding, { startActivity(Intent(requireContext(), it)) }, show) {
            DnsActivityCard(activity, stringResource(R.string.dns_history_blocked_queries), summary)
            HorizonCard(stringResource(R.string.firewall_history_view), stringResource(R.string.firewall_history_card), null, { show(Destination.Firewall) })
        }
        activity.Screen()
    }
}

/** [blocked] leads; then the diagnostics, one row each: a tap opens a test's screen with [onOpen], or the connections or the logs with [onShow]. */
@Composable
fun DiagnosticsHub(padding: PaddingValues, onOpen: (Class<out Activity>) -> Unit, onShow: (Destination) -> Unit, blocked: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(vertical = 8.dp).testTag(DIAGNOSTICS_HUB)) {
        blocked()
        Tool(R.string.connection_check, R.string.connection_check_summary, R.drawable.ic_security) { onOpen(ConnectionCheckActivity::class.java) }
        Tool(R.string.stun_test, R.string.stun_test_summary, R.drawable.ic_nat) { onOpen(StunActivity::class.java) }
        Tool(R.string.menu_connections, R.string.diagnostics_connections_summary, R.drawable.ic_swap_horiz) { onShow(Destination.Connections) }
        Tool(R.string.menu_log, R.string.diagnostics_logs_summary, R.drawable.ic_bug_report) { onShow(Destination.Logs) }
    }
}

@Composable
private fun Tool(title: Int, summary: Int, icon: Int, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Plate(icon, MaterialTheme.colorScheme.primary)
    Column(Modifier.padding(start = 16.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(summary), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Test tag of the diagnostics hub. */
const val DIAGNOSTICS_HUB = "diagnostics_hub"
