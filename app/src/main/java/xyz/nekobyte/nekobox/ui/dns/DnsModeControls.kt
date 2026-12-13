package xyz.nekobyte.nekobox.ui.dns

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.validStandaloneEndpoint
import xyz.nekobyte.nekobox.ui.MainActivity
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.SettingRow

private fun lockdown() = if (Build.VERSION.SDK_INT >= 29) runCatching { VpnService().isLockdownEnabled }.getOrNull() else null

@Composable
internal fun DnsModeControls(highlighted: Boolean, chooseResolver: () -> Unit) {
    val main = LocalActivity.current as? MainActivity
    val store = DataStore.configurationStore
    val mode by remember { store.flow(DnsSettings.MODE) { DnsSettings.mode } }.collectAsState(DnsSettings.mode)
    val endpoint by remember { store.flow(DnsSettings.ENDPOINT) { DnsSettings.endpoint } }.collectAsState(DnsSettings.endpoint)
    val secondary by remember { store.flow(DnsSettings.SECONDARY) { DnsSettings.secondary } }.collectAsState(DnsSettings.secondary)
    val vpn by remember { store.flow(Key.SERVICE_MODE) { DataStore.serviceMode == Key.MODE_VPN } }.collectAsState(DataStore.serviceMode == Key.MODE_VPN)
    val state by DataStore.serviceStates.collectAsState()
    val scope = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<DnsMode?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    val consent by remember { store.flow(DnsSettings.DNS_ONLY_CONSENT) { DnsSettings.dnsOnlyConsent } }.collectAsState(DnsSettings.dnsOnlyConsent)
    val local = mode != DnsMode.PROFILE
    val ready = endpoint?.let(::validStandaloneEndpoint) == true
    val choices = listOf(
        ChoiceRow(stringResource(R.string.dns_mode_profile), stringResource(R.string.dns_mode_profile_hint)),
        ChoiceRow(stringResource(R.string.dns_mode_only), stringResource(R.string.dns_mode_only_hint)),
        ChoiceRow(stringResource(R.string.dns_mode_full), stringResource(R.string.dns_mode_full_hint)),
    )
    fun save(target: DnsMode, exception: Boolean = false) {
        confirm = null
        if (busy) return
        busy = true
        scope.launch {
            try {
                check(DataStore.serviceState == BaseService.State.Stopped)
                val expected = mode.name
                store.awaitWrites()
                check(withContext(Dispatchers.IO) { main?.connection?.service?.selectDnsMode(expected, target.name, exception) == true })
                store.refreshSuspend()
                failure = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = true
            } finally {
                busy = false
            }
        }
    }
    var privateDns by remember { mutableStateOf(false) }
    if (main != null && Build.VERSION.SDK_INT >= 28) {
        LifecycleResumeEffect(main, state) {
            val manager = main.getSystemService(ConnectivityManager::class.java)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    privateDns = properties.isPrivateDnsActive
                }

                override fun onLost(network: Network) {
                    privateDns = false
                }
            }
            privateDns = manager.getLinkProperties(manager.activeNetwork)?.isPrivateDnsActive == true
            val registered = runCatching { manager.registerDefaultNetworkCallback(callback) }.isSuccess
            onPauseOrDispose {
                if (registered) manager.unregisterNetworkCallback(callback)
            }
        }
    }
    val stopped = state == BaseService.State.Stopped
    Column(Modifier.fillMaxWidth()) {
        SettingRow(
            choices[mode.ordinal].name,
            if (stopped) choices[mode.ordinal].summary else stringResource(R.string.dns_mode_stop_first),
            painterResource(R.drawable.ic_vpn_lock),
            { choosing = true },
            Modifier.testTag("dns_mode_picker"),
            enabled = stopped && !busy,
            highlighted = highlighted,
            onClickLabel = stringResource(R.string.dns_screen_mode),
        ) { androidx.compose.material3.Icon(painterResource(R.drawable.ic_arrow_drop_down), null) }
        if (local || failure) {
            val note = when {
                failure -> R.string.dns_service_invalid
                !vpn -> R.string.dns_filter_vpn_required
                !ready -> R.string.dns_mode_resolver_required
                mode == DnsMode.DNS_ONLY && consent -> R.string.dns_mode_unprotected
                else -> R.string.dns_service_direct
            }
            Text(stringResource(note), Modifier.padding(start = 56.dp, end = 16.dp, bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        if (mode == DnsMode.DNS_ONLY && consent && stopped) {
            TextButton({ save(DnsMode.PROFILE) }, Modifier.padding(start = 48.dp, end = 16.dp), enabled = !busy) {
                Text(stringResource(R.string.dns_revoke_exception))
            }
        }
        if (privateDns) {
            Text(stringResource(R.string.dns_private_notice), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
        }
        if (main != null && !DataStore.showBottomBar) {
            Button(
                onClick = main::connectOrStop,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("dns_connect"),
                enabled = !busy && (state.canStop || (stopped && (!local || (vpn && ready)))),
            ) { Text(stringResource(if (state.canStop) R.string.stop else R.string.connect)) }
        }
    }
    if (choosing) {
        ChoiceDialog(stringResource(R.string.dns_screen_mode), choices, mode.ordinal, { choosing = false }) { index ->
            val target = DnsMode.entries[index]
            if (target == DnsMode.PROFILE) save(target) else confirm = target
        }
    }
    val target = confirm ?: return
    val restricted = target == DnsMode.DNS_ONLY && lockdown() != false
    val recommendFull = target == DnsMode.DNS_ONLY && (restricted || DataStore.killSwitch)
    val primary = if (recommendFull) DnsMode.FULL_LOCAL else target
    val dismiss = { confirm = null }
    NekoDialog(dismiss, choices[target.ordinal].name, {
        DialogButton(stringResource(android.R.string.cancel), onClick = dismiss)
        if (!ready && vpn) {
            DialogButton(stringResource(R.string.dns_mode_choose)) {
                dismiss()
                chooseResolver()
            }
        }
        if (ready && vpn) DialogButton(stringResource(if (primary == DnsMode.FULL_LOCAL) R.string.dns_mode_use_full else R.string.dns_mode_use_only)) { save(primary) }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Text(stringResource(R.string.dns_mode_direct_warning))
            val message = when {
                !vpn -> R.string.dns_mode_needs_vpn
                !ready -> R.string.dns_mode_resolver_required
                restricted -> R.string.dns_mode_lockdown
                recommendFull -> R.string.dns_mode_kill_switch
                else -> null
            }
            if (ready) Text(endpoint!!.url.substringBefore('?'), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
            if (ready) {
                secondary?.let {
                    Text("${stringResource(R.string.dns_secondary)}: ${it.url}", Modifier.padding(top = 8.dp))
                    Text(stringResource(R.string.dns_secondary_hint), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (message != null) Text(stringResource(message), Modifier.padding(top = 12.dp))
            if (vpn && ready && recommendFull && !restricted) {
                TextButton({ save(DnsMode.DNS_ONLY, exception = true) }) { Text(stringResource(R.string.dns_mode_exception)) }
            }
        }
    }
}
