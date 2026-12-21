package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.FirewallSignals
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.firewall.FIREWALL_POLICY
import xyz.nekobyte.nekobox.firewall.FirewallDraft
import xyz.nekobyte.nekobox.firewall.FirewallPolicy
import xyz.nekobyte.nekobox.firewall.FirewallSwitch
import xyz.nekobyte.nekobox.firewall.installations
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow

class FirewallFragment : ComposeToolbarFragment() {
    override val title = R.string.firewall_title

    @Composable
    override fun Screen(bottomRoom: Dp) {
        var apps by rememberSaveable { mutableStateOf(false) }
        val store = DataStore.configurationStore
        val raw by remember { store.flow(FIREWALL_POLICY) { store.getString(FIREWALL_POLICY) } }.collectAsState(store.getString(FIREWALL_POLICY))
        val blocked by remember { store.flow(Key.BLOCKED_APPS) { store.getString(Key.BLOCKED_APPS) } }.collectAsState(store.getString(Key.BLOCKED_APPS))
        val draft = remember(raw, blocked) { runCatching { FirewallDraft(raw, blocked) }.getOrNull() }
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        var busy by remember { mutableStateOf(false) }
        fun save(change: suspend () -> Boolean) {
            if (busy) return
            busy = true
            scope.launch {
                try {
                    check(withContext(NonCancellable + Dispatchers.IO) { change() })
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Toast.makeText(context, R.string.firewall_save_failed, Toast.LENGTH_LONG).show()
                } finally {
                    busy = false
                }
            }
        }
        ScreenBackHandler(apps) { apps = false }
        NekoScaffold(stringResource(if (apps) R.string.firewall_apps else title), ::openDrawer, bottomRoom, onUp = if (apps) ({ apps = false }) else null) { padding ->
            when {
                draft == null -> Text(stringResource(R.string.firewall_read_failed), Modifier.padding(padding).padding(16.dp))
                apps -> FirewallApps(padding, draft, busy, ::save)
                else -> FirewallControls(padding, draft.policy, busy, { apps = true }) { change -> save { draft.save(change()) } }
            }
        }
    }
}

@Composable
private fun FirewallControls(
    padding: PaddingValues,
    policy: FirewallPolicy,
    busy: Boolean,
    openApps: () -> Unit,
    change: (suspend () -> FirewallPolicy) -> Unit,
) {
    val context = LocalContext.current
    val store = DataStore.configurationStore
    val vpn by remember { store.flow(Key.SERVICE_MODE) { DataStore.serviceMode } }.collectAsState(DataStore.serviceMode)
    val dns by remember { store.flow(DnsSettings.MODE) { DnsSettings.mode } }.collectAsState(DnsSettings.mode)
    var permission by remember { mutableStateOf(false) }
    var disclose by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        permission = FirewallSignals.accessibilityEnabled(context)
        onPauseOrDispose { }
    }
    fun toggle(option: FirewallSwitch, enabled: Boolean) {
        change { policy.copy(switches = if (enabled) policy.switches + option else policy.switches - option) }
    }

    @Composable
    fun option(key: FirewallSwitch, title: Int, summary: Int) {
        SwitchRow(stringResource(title), stringResource(summary), null, key in policy.switches, { toggle(key, it) }, enabled = !busy)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)) {
        if (vpn != Key.MODE_VPN || dns == DnsMode.DNS_ONLY) {
            Text(stringResource(R.string.blocked_apps_inactive), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        }
        if (dns == DnsMode.FULL_LOCAL) {
            Text(stringResource(R.string.firewall_local_scope), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
        }
        SettingRow(stringResource(R.string.firewall_apps), stringResource(R.string.firewall_apps_hint), painterResource(R.drawable.ic_block), openApps)
        SwitchRow(stringResource(R.string.firewall_new), stringResource(R.string.firewall_new_hint), null, policy.known != null, { enable ->
            change {
                val known = if (enable) installations(context.packageManager).mapValues { it.value.installedAt } else null
                policy.copy(known = known)
            }
        }, enabled = !busy)
        SectionHeader(stringResource(R.string.firewall_universal))
        Text(stringResource(R.string.firewall_scope), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
        option(FirewallSwitch.LOCKDOWN, R.string.firewall_lockdown, R.string.firewall_lockdown_hint)
        option(FirewallSwitch.LOCK, R.string.firewall_locked, R.string.firewall_locked_hint)
        val background = FirewallSwitch.BACKGROUND in policy.switches
        SwitchRow(
            stringResource(R.string.firewall_background),
            stringResource(R.string.firewall_background_hint),
            null,
            background,
            { if (it) disclose = true else toggle(FirewallSwitch.BACKGROUND, false) },
            enabled = !busy,
        )
        if (background && permission && Build.VERSION.SDK_INT < 33) {
            SettingRow(stringResource(R.string.firewall_legacy_window), stringResource(R.string.firewall_legacy_window_hint), null, null)
        }
        if (background && !permission) {
            SettingRow(stringResource(R.string.firewall_permission), stringResource(R.string.firewall_permission_missing), painterResource(R.drawable.ic_security), { disclose = true })
        }
        option(FirewallSwitch.UNKNOWN, R.string.firewall_unknown, R.string.firewall_unknown_hint)
        option(FirewallSwitch.STRICT_DNS, R.string.firewall_dns, R.string.firewall_dns_hint)
        option(FirewallSwitch.HTTP, R.string.firewall_http, R.string.firewall_http_hint)
        option(FirewallSwitch.UDP, R.string.firewall_udp, R.string.firewall_udp_hint)
        FirewallActivityLog()
    }
    if (disclose) {
        ConfirmDialog(
            stringResource(R.string.firewall_background),
            stringResource(R.string.firewall_disclosure),
            stringResource(if (permission) R.string.firewall_enable else R.string.firewall_permission),
            { disclose = false },
        ) {
            if (permission) {
                toggle(FirewallSwitch.BACKGROUND, true)
            } else {
                runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .onFailure { Toast.makeText(context, R.string.firewall_permission_missing, Toast.LENGTH_LONG).show() }
            }
        }
    }
}
