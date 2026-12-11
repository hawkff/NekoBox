package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SettingRow

/** Diagnostics: the tests of the network, each on its screen, and the live connections and the logs, pushed on this one. */
class DiagnosticsFragment : ComposeToolbarFragment() {
    override val title = R.string.diagnostics

    @Composable
    override fun Screen(bottomRoom: Dp) = NekoScaffold(stringResource(title), ::openDrawer, bottomRoom) { padding ->
        DiagnosticsHub(padding, { startActivity(Intent(requireContext(), it)) }, (requireActivity() as MainActivity)::show)
    }
}

/** The diagnostics, one row each: a tap opens a test's screen with [onOpen], or the connections or the logs with [onShow]. */
@Composable
fun DiagnosticsHub(padding: PaddingValues, onOpen: (Class<out Activity>) -> Unit, onShow: (Destination) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(vertical = 8.dp).testTag(DIAGNOSTICS_HUB)) {
        SettingRow(stringResource(R.string.connection_check), stringResource(R.string.connection_check_summary), painterResource(R.drawable.ic_security), { onOpen(ConnectionCheckActivity::class.java) })
        SettingRow(stringResource(R.string.stun_test), stringResource(R.string.stun_test_summary), painterResource(R.drawable.ic_nat), { onOpen(StunActivity::class.java) })
        SettingRow(stringResource(R.string.menu_connections), stringResource(R.string.diagnostics_connections_summary), painterResource(R.drawable.ic_swap_horiz), { onShow(Destination.Connections) })
        SettingRow(stringResource(R.string.menu_log), stringResource(R.string.diagnostics_logs_summary), painterResource(R.drawable.ic_bug_report), { onShow(Destination.Logs) })
    }
}

/** Test tag of the diagnostics hub. */
const val DIAGNOSTICS_HUB = "diagnostics_hub"
