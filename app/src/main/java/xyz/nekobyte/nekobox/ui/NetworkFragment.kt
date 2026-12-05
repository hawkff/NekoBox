package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.databinding.LayoutNetworkBinding
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.compose.SettingRow

/** The Network tab of Tools: the diagnostics that test the network, each opening its screen. */
class NetworkFragment : NamedFragment(R.layout.layout_network) {

    override fun name0() = app.getString(R.string.tools_network)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // The View scroller around it keeps the room for the floating bars and the connect button, as Tools' tabs do.
        LayoutNetworkBinding.bind(view).diagnostics.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            // Before Android 11 a view that consumes the window insets ends their dispatch: the drawer after it would get none.
            consumeWindowInsets = false
            setContent { NekoTheme { DiagnosticsHub { startActivity(Intent(requireContext(), it)) } } }
        }
    }
}

/** A diagnostic of the hub: its icon, name, what it tells, and its screen. */
private class Diagnostic(@DrawableRes val icon: Int, @StringRes val title: Int, @StringRes val summary: Int, val activity: Class<out Activity>)

private val DIAGNOSTICS = listOf(
    Diagnostic(R.drawable.ic_security, R.string.connection_check, R.string.connection_check_summary, ConnectionCheckActivity::class.java),
    Diagnostic(R.drawable.ic_nat, R.string.stun_test, R.string.stun_test_summary, StunActivity::class.java),
)

/** The diagnostics, one row each; a tap opens [onOpen] with the diagnostic's screen. */
@Composable
fun DiagnosticsHub(onOpen: (Class<out Activity>) -> Unit) {
    Column(Modifier.padding(vertical = 8.dp).testTag(DIAGNOSTICS_HUB)) {
        for (diagnostic in DIAGNOSTICS) {
            SettingRow(stringResource(diagnostic.title), stringResource(diagnostic.summary), painterResource(diagnostic.icon), { onOpen(diagnostic.activity) })
        }
    }
}

/** Test tag of the diagnostics hub. */
const val DIAGNOSTICS_HUB = "diagnostics_hub"
