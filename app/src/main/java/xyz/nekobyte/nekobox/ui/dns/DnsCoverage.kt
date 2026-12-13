package xyz.nekobyte.nekobox.ui.dns

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.dns.DnsCoveragePath
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.checkDnsCoverage
import xyz.nekobyte.nekobox.dns.dnsCoveragePath
import xyz.nekobyte.nekobox.dns.runningFilter
import xyz.nekobyte.nekobox.ui.MainActivity
import xyz.nekobyte.nekobox.ui.ServiceReload
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.SettingRow

@Composable
internal fun DnsCoverageControls() {
    var open by remember { mutableStateOf(false) }
    SettingRow(
        stringResource(R.string.dns_coverage_title),
        stringResource(R.string.dns_coverage_summary),
        painterResource(R.drawable.ic_info),
        { open = true },
        Modifier.testTag("dns_coverage"),
    )
    if (open) CoverageDialog { open = false }
}

private data class Coverage(
    val service: INekoBoxService?,
    val filtered: Boolean?,
    val custom: Boolean,
    val path: DnsCoveragePath,
)

private fun networkChanges() = callbackFlow<Unit> {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            trySend(Unit)
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(Unit)
        }

        override fun onLost(network: Network) {
            trySend(Unit)
        }
    }
    val registered = runCatching { NekoBox.connectivity.registerDefaultNetworkCallback(callback) }.isSuccess
    trySend(Unit)
    awaitClose { if (registered) NekoBox.connectivity.unregisterNetworkCallback(callback) }
}.conflate()

@Composable
private fun CoverageDialog(close: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val main = LocalActivity.current as? MainActivity
    val state by DataStore.serviceStates.collectAsState()
    val store = DataStore.configurationStore
    val mode by remember { store.flow(DnsSettings.MODE) { DnsSettings.mode } }.collectAsState(DnsSettings.mode)
    val vpn by remember { store.flow(Key.SERVICE_MODE) { DataStore.serviceMode == Key.MODE_VPN } }.collectAsState(DataStore.serviceMode == Key.MODE_VPN)
    var coverage by remember(state, mode, vpn) { mutableStateOf<Coverage?>(null) }
    LaunchedEffect(owner, state, mode, vpn) {
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val service = main?.connection?.takeIf { it.boundMode == Key.MODE_VPN && state.connected }?.service
            val custom = withContext(Dispatchers.IO) {
                mode == DnsMode.PROFILE && runCatching {
                    val id = if (state.connected) service?.runningProfileId else DataStore.selectedProxy
                    val profile = id?.let { ProfileDatabase.proxyDao.getById(it) }
                    profile?.type == ProxyEntity.TYPE_CONFIG && profile.configBean?.type == 0
                }.getOrDefault(false)
            }
            try {
                networkChanges().collect {
                    coverage = withContext(Dispatchers.IO) {
                        val filtered = runCatching { service?.runningFilter() }.getOrNull()
                        val path = runCatching { dnsCoveragePath() }.getOrDefault(DnsCoveragePath())
                        Coverage(service, filtered, custom, path)
                    }
                }
            } finally {
                coverage = null
            }
        }
    }
    val current = coverage
    val pending by ServiceReload.pending.collectAsState()
    val fakeDns by remember { store.flow(Key.ENABLE_FAKEDNS) { DataStore.enableFakeDns } }.collectAsState(DataStore.enableFakeDns)
    val offerReal = vpn && mode == DnsMode.PROFILE && current?.custom == false && fakeDns
    var confirm by remember(offerReal) { mutableStateOf(false) }
    val split = vpn && mode == DnsMode.PROFILE && DataStore.proxyApps
    val individual = DataStore.individual
    val apps = remember(split, individual) { if (split) splitPackages(individual) else emptyList() }
    val exemptions = DnsSettings.apps
    val exempt = remember(exemptions) { exemptions.lines().filter { it.isNotBlank() }.distinct() }
    NekoDialog(close, stringResource(R.string.dns_coverage_title), { DialogButton(stringResource(R.string.close), onClick = close) }) {
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            item {
                Column {
                    CoverageCheck(state, vpn, current)
                    if (mode != DnsMode.PROFILE && current?.filtered == true && !pending) {
                        current.service?.let { ResolverCheck(it, current.path.network) }
                    }
                    Heading(R.string.dns_filter_limits)
                    Note(
                        when {
                            Build.VERSION.SDK_INT < 28 -> R.string.dns_coverage_private_unsupported
                            current?.path?.privateDns == true -> R.string.dns_private_notice
                            current?.path?.privateDns == false -> R.string.dns_coverage_private_inactive
                            else -> R.string.dns_coverage_private_unknown
                        },
                    )
                    Note(R.string.dns_coverage_bypass)
                    Heading(R.string.dns_coverage_saved)
                    if (pending) Note(R.string.dns_filter_deferred)
                    if (current?.custom == false) {
                        Note(if (DnsSettings.cname) R.string.dns_coverage_alias else R.string.dns_coverage_no_alias)
                        if (offerReal) {
                            Note(R.string.dns_filter_fakeip)
                            TextButton({ confirm = true }) { Text(stringResource(R.string.dns_coverage_real)) }
                        }
                    }
                    if (vpn) Note(splitSummary(mode, split, DataStore.bypass, apps.isEmpty()))
                }
            }
            items(apps) { Text(it, style = MaterialTheme.typography.bodyMedium) }
            item {
                Text(stringResource(R.string.dns_filter_apps, exempt.size), Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
                if (exempt.isNotEmpty()) Note(R.string.dns_filter_apps_hint)
            }
            items(exempt) { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
    if (confirm && offerReal) {
        ConfirmDialog(
            stringResource(R.string.dns_coverage_confirm),
            stringResource(R.string.dns_coverage_warning),
            stringResource(R.string.dns_coverage_disable),
            { confirm = false },
        ) {
            DataStore.enableFakeDns = false
            ServiceReload.changed()
        }
    }
}

internal fun splitPackages(raw: String) = raw.lines().filter { it.isNotBlank() && it != BuildConfig.APPLICATION_ID }.distinct()

internal fun splitSummary(mode: DnsMode, split: Boolean, bypass: Boolean, empty: Boolean) = when {
    mode == DnsMode.DNS_ONLY -> R.string.dns_coverage_only
    mode == DnsMode.FULL_LOCAL -> R.string.dns_coverage_full
    !split -> R.string.dns_coverage_no_split
    empty -> if (bypass) R.string.split_tunneling_skip_none else R.string.split_tunneling_only_none
    bypass -> R.string.dns_coverage_excluded
    else -> R.string.dns_coverage_included
}

@Composable
private fun CoverageCheck(state: BaseService.State, vpn: Boolean, coverage: Coverage?) {
    val service = coverage?.service
    val network = coverage?.path?.network
    val status = when {
        !vpn -> R.string.dns_filter_vpn_required
        state == BaseService.State.Connecting -> R.string.connecting
        state == BaseService.State.Stopping -> R.string.stopping
        state == BaseService.State.Stopped -> R.string.dns_coverage_stopped
        coverage == null -> R.string.check_running
        coverage.filtered == null -> R.string.dns_coverage_unknown
        !coverage.filtered -> R.string.dns_coverage_off
        else -> R.string.dns_coverage_running
    }
    Text(stringResource(status), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleMedium)
    if (coverage?.custom == true) Note(R.string.dns_coverage_custom)
    if (Build.VERSION.SDK_INT < 29) {
        Note(R.string.dns_coverage_old)
        return
    }
    if (!vpn || !state.connected || coverage?.filtered != true || service == null) return
    if (network == null) {
        Note(R.string.dns_coverage_unavailable)
    } else {
        var busy by remember(coverage) { mutableStateOf(false) }
        var result by remember(coverage) { mutableStateOf<Boolean?>(null) }
        if (busy) {
            val owner = LocalLifecycleOwner.current
            LaunchedEffect(coverage, owner) {
                owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    if (!busy) return@repeatOnLifecycle
                    try {
                        result = checkDnsCoverage(service, network)
                    } finally {
                        busy = false
                    }
                }
            }
        }
        Note(R.string.dns_coverage_scope)
        Button({ busy = true }, Modifier.testTag("dns_coverage_check"), enabled = !busy) { Text(stringResource(R.string.connection_check_start)) }
        val message = when {
            busy -> R.string.check_running
            result == true -> R.string.dns_coverage_captured
            result == false -> R.string.dns_coverage_missed
            else -> return
        }
        Text(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ResolverCheck(service: INekoBoxService, network: Network?) {
    val scope = rememberCoroutineScope()
    var checking by remember(service, network) { mutableStateOf(false) }
    var result by remember(service, network) { mutableStateOf<String?>(null) }
    val secondary by remember { DataStore.configurationStore.flow(DnsSettings.SECONDARY) { DnsSettings.secondary } }.collectAsState(DnsSettings.secondary)
    val context = androidx.compose.ui.platform.LocalContext.current
    Heading(R.string.dns_resolver_check)
    Note(R.string.dns_resolver_check_hint)
    for (backup in if (secondary == null) listOf(false) else listOf(false, true)) {
        val label = stringResource(if (backup) R.string.dns_secondary else R.string.dns_screen_standalone)
        TextButton(
            {
                checking = true
                result = null
                scope.launch {
                    try {
                        val ok = withContext(Dispatchers.IO) { runCatching { service.checkEncryptedResolver(backup) }.getOrDefault(false) }
                        result = context.getString(if (ok) R.string.dns_resolver_ok else R.string.dns_resolver_failure, label)
                    } finally {
                        checking = false
                    }
                }
            },
            enabled = !checking,
        ) { Text(stringResource(R.string.dns_resolver_test, label)) }
    }
    val message = if (checking) stringResource(R.string.check_running) else result
    if (message != null) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Heading(label: Int) {
    Text(stringResource(label), Modifier.padding(top = 20.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Note(label: Int) {
    Text(stringResource(label), Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}
