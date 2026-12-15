package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BlockedApps
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ui.compose.AppPicker
import xyz.nekobyte.nekobox.ui.compose.AppSelection
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog

@Composable
internal fun BlockedAppsPage(padding: PaddingValues) {
    val ownUid = LocalContext.current.applicationInfo.uid
    val selection = remember { AppSelection({ DataStore.blockedApps }) { DataStore.blockedApps = it } }
    val store = DataStore.configurationStore
    LaunchedEffect(selection) { store.flow(Key.BLOCKED_APPS) { DataStore.blockedApps }.collect(selection::show) }
    val service by remember { store.flow(Key.SERVICE_MODE) { DataStore.serviceMode } }.collectAsState(DataStore.serviceMode)
    val dns by remember { store.flow(DnsSettings.MODE) { DnsSettings.mode } }.collectAsState(DnsSettings.mode)
    val bypassLan by remember { store.flow(Key.BYPASS_LAN) { DataStore.bypassLan } }.collectAsState(DataStore.bypassLan)
    var clear by remember { mutableStateOf(false) }
    AppPicker(selection, appsOnly = true, contentPadding = padding, include = { BlockedApps.eligible(it.uid, ownUid) }) {
        item(key = "scope") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                if (service != Key.MODE_VPN || dns == DnsMode.DNS_ONLY) {
                    Text(stringResource(R.string.blocked_apps_inactive), Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(R.string.blocked_apps_scope), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.blocked_apps_limits),
                    Modifier.padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (bypassLan && service == Key.MODE_VPN && dns == DnsMode.PROFILE) {
                    Text(stringResource(R.string.blocked_apps_discovery), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.split_tunneling_selected, selection.selectedCount),
                        Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    TextButton({ clear = true }, enabled = selection.selectedCount > 0) { Text(stringResource(R.string.clear_selections)) }
                }
            }
        }
    }
    if (clear) {
        ConfirmDialog(
            stringResource(R.string.clear_selections),
            stringResource(R.string.blocked_apps_clear),
            stringResource(R.string.clear_selections),
            { clear = false },
            selection::clear,
        )
    }
}
