package xyz.nekobyte.nekobox.ui.dns

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsEchRole
import xyz.nekobyte.nekobox.dns.DnsResolverEch
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.SettingRow

private class EchSelection(val role: DnsEchRole, val saved: Map<String, String?>) {
    private val resolver = saved[role.resolverKey]
    private val endpoint = if (role.local) DnsSettings.decodeEndpoint(resolver) else null
    val url = when (role) {
        DnsEchRole.REMOTE -> firstResolver(resolver ?: DataStore.DEFAULT_REMOTE_DNS)
        DnsEchRole.DIRECT -> firstResolver(resolver ?: DataStore.DEFAULT_DIRECT_DNS)
        else -> endpoint?.url
    }.orEmpty()
    val name = if (endpoint?.oblivious == true) null else DnsResolverEch.serverName(url)
    val enabled = saved[role.key] != null
    val binding = if (name == null) {
        null
    } else {
        try {
            DnsResolverEch.binding(role, url, saved[role.key], endpoint?.bootstrap)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    val bootstrap = endpoint?.bootstrap ?: binding?.bootstrap.orEmpty()
    val stale = enabled && binding == null && !(role == DnsEchRole.SECONDARY && endpoint == null)
}

@Composable
internal fun DnsResolverEchControls(highlighted: Boolean = false) {
    val store = DataStore.configurationStore
    val keys = remember { DnsResolverEch.keys + DnsEchRole.entries.map { it.resolverKey } }
    val saved by remember { keys.map { store.flow(it) { store.getStrings(keys) } }.merge() }
        .collectAsState(remember { store.getStrings(keys) })
    val selections = remember(saved) { DnsEchRole.entries.associateWith { EchSelection(it, saved) } }
    val primary = selections.getValue(DnsEchRole.PRIMARY)
    val secondary = selections.getValue(DnsEchRole.SECONDARY)
    val needsBackup = secondary.url.isNotEmpty() && secondary.binding == null
    val stale = selections.values.firstOrNull { it.stale }
    val configured = selections.values.filter { it.binding != null }.map { stringResource(it.role.title) }
    val summary = when {
        stale != null -> stringResource(R.string.dns_ech_rebind, stringResource(stale.role.title))
        primary.enabled && needsBackup -> stringResource(R.string.dns_ech_fallback)
        configured.isEmpty() -> stringResource(R.string.dns_ech_summary)
        else -> stringResource(R.string.dns_ech_required, configured.joinToString())
    }
    var choosing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<EchSelection?>(null) }
    val title = stringResource(R.string.dns_ech_title)
    SettingRow(title, summary, painterResource(R.drawable.ic_lock), { choosing = true }, Modifier.testTag("dns_ech"), highlighted = highlighted) {
        Icon(painterResource(R.drawable.ic_arrow_drop_down), null)
    }
    val selection = editing
    if (selection != null) {
        ResolverEchEditor(selection, primary.enabled, needsBackup, onDismiss = { editing = null })
    } else if (choosing) {
        val dismiss = { choosing = false }
        NekoDialog(dismiss, title, { DialogButton(stringResource(android.R.string.cancel), onClick = dismiss) }) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.dns_ech_hint), Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.bodyMedium)
                for ((role, item) in selections) {
                    val status = when {
                        item.stale -> stringResource(R.string.dns_ech_rebind, stringResource(role.title))
                        item.binding != null -> stringResource(R.string.dns_ech_required, item.name.orEmpty())
                        item.name == null -> stringResource(R.string.dns_ech_unsupported)
                        else -> "${stringResource(R.string.off)} · ${item.name}"
                    }
                    SettingRow(
                        stringResource(role.title),
                        status,
                        null,
                        { editing = item },
                        Modifier.testTag("dns_ech_${role.resolverKey}"),
                        enabled = item.name != null || item.enabled,
                    )
                }
            }
        }
    }
}

@Composable
private fun ResolverEchEditor(selection: EchSelection, primaryEnabled: Boolean, needsBackup: Boolean, onDismiss: () -> Unit) {
    val role = selection.role
    val name = selection.name
    var ip by remember { mutableStateOf(selection.bootstrap) }
    var config by remember { mutableStateOf(selection.binding?.config.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val validIp = remember(name, ip) { name != null && DnsResolverEch.validBootstrap(name, ip.trim()) }
    val validConfig = remember(config) { config.isNotBlank() && runCatching { canonicalEchConfig(config) }.isSuccess }
    val blocked = role == DnsEchRole.PRIMARY && needsBackup
    val required = role == DnsEchRole.SECONDARY && primaryEnabled && selection.url.isNotEmpty()
    fun save(value: String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(NonCancellable) {
                    check(DataStore.configurationStore.putStringsIf(selection.saved, mapOf(role.key to value)))
                    if (DnsSettings.local == role.local) DnsSettings.changed()
                }
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    val dismiss = { if (!busy) onDismiss() }
    NekoDialog(dismiss, "ECH · ${stringResource(role.title)}", {
        DialogButton(stringResource(android.R.string.cancel), !busy, dismiss)
        DialogButton(stringResource(R.string.dns_filter_save), !busy && !blocked && validIp && validConfig) {
            save(DnsResolverEch.encode(role, selection.url, ip.trim(), config))
        }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            if (name != null) Text(name, style = MaterialTheme.typography.titleMedium)
            if (selection.stale) Text(stringResource(R.string.dns_ech_rebind, stringResource(role.title)), style = MaterialTheme.typography.bodyMedium)
            if (role.local) Text(stringResource(R.string.dns_ech_fallback), style = MaterialTheme.typography.bodyMedium)
            if (name != null && !blocked) {
                if (role.local) {
                    Text(stringResource(R.string.dns_screen_connect_ip, ip), style = MaterialTheme.typography.bodyMedium)
                } else {
                    OutlinedTextField(
                        ip, { ip = it }, Modifier.fillMaxWidth().padding(top = 12.dp).testTag("dns_ech_bootstrap"),
                        enabled = !busy, singleLine = true, label = { Text(stringResource(R.string.dns_screen_bootstrap)) },
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                        isError = ip.isNotBlank() && !validIp,
                        supportingText = { Text(stringResource(R.string.dns_screen_bootstrap_hint)) },
                    )
                }
                val invalid = config.isNotBlank() && !validConfig
                OutlinedTextField(
                    config, { config = it }, Modifier.fillMaxWidth().padding(top = 12.dp).testTag("dns_ech_config"),
                    enabled = !busy, minLines = 3, maxLines = 6, label = { Text(stringResource(R.string.dns_ech_config)) },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), isError = invalid,
                    supportingText = { Text(stringResource(if (invalid) R.string.ech_config_invalid else R.string.dns_ech_format)) },
                )
            }
            if (selection.enabled) {
                TextButton({ save(null) }, enabled = !busy && !required) { Text(stringResource(R.string.dns_ech_disable)) }
            }
            if (failed) {
                Text(
                    stringResource(R.string.dns_ech_save_failed),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}
