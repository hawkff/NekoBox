package xyz.nekobyte.nekobox.ui.dns

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DNSCRYPT_SCHEME
import xyz.nekobyte.nekobox.dns.DnsEchRole
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsPreset
import xyz.nekobyte.nekobox.dns.DnsPresetGroup
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.displayHost
import xyz.nekobyte.nekobox.dns.dnsCryptStamp
import xyz.nekobyte.nekobox.dns.protocolLabel
import xyz.nekobyte.nekobox.dns.validStandaloneEndpoint
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.SettingKind
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.normalizeForSearch
import xyz.nekobyte.nekobox.ui.settingValue

private data class ResolverValue(val text: String, val bootstrap: String? = null, val relay: String? = null, val relayBootstrap: String? = null) {
    val first = firstResolver(text)
    fun matches(preset: DnsPreset) = first == preset.endpoint.url && (bootstrap == null || (bootstrap == preset.endpoint.bootstrap && relay == preset.endpoint.relay))
}

private fun SettingItem.resolverValue(): ResolverValue {
    val endpoint = when (key) {
        DnsSettings.ENDPOINT -> DnsSettings.endpoint
        DnsSettings.SECONDARY -> DnsSettings.secondary
        else -> return ResolverValue(settingValue(this) as String)
    }
    return ResolverValue(endpoint?.url.orEmpty(), endpoint?.bootstrap.orEmpty(), endpoint?.relay, endpoint?.relayBootstrap)
}

@Composable
internal fun DnsSecondaryResolver(presets: List<DnsPreset>) {
    val row = SettingItem(
        SettingKind.ACTION,
        DnsSettings.SECONDARY,
        stringResource(R.string.dns_secondary),
        stringResource(R.string.dns_secondary_hint),
        R.drawable.ic_lock,
        null,
    )
    var choosing by rememberSaveable { mutableStateOf(false) }
    DnsResolverRow(row, presets, highlighted = false) { choosing = true }
    if (choosing) DnsResolverPicker(row, presets, onDismiss = { choosing = false })
}

@Composable
internal fun DnsResolverRow(row: SettingItem, presets: List<DnsPreset>, highlighted: Boolean, onClick: () -> Unit) {
    val changes = remember(row) { DataStore.configurationStore.flow(requireNotNull(row.key)) { row.resolverValue() } }
    val current by changes.collectAsState(remember(row) { row.resolverValue() })
    val address = current.first
    val secondary = row.key == DnsSettings.SECONDARY
    val summary = when (address) {
        null -> stringResource(if (secondary) R.string.off else R.string.dns_screen_choose)

        "local" -> stringResource(R.string.dns_screen_system)

        else -> {
            val shown = DnsEndpoint(address, current.bootstrap.orEmpty(), current.relay)
            val authority = shown.displayHost()
            val name = presets.firstOrNull(current::matches)?.name
            val protocol = shown.protocolLabel()
            if (secondary && name != null) "$name · $protocol\n$authority" else "${name ?: authority} · $protocol"
        }
    }
    SettingRow(
        row.title,
        if (address == "local") summary else "$summary\n${row.summary}",
        painterResource(if (row.key == DnsSettings.ENDPOINT) R.drawable.ic_lock else row.icon),
        onClick,
        Modifier.testTag("dns_resolver_${row.key}"),
        highlighted = highlighted,
    ) { Icon(painterResource(R.drawable.ic_arrow_drop_down), null) }
}

@Composable
internal fun DnsResolverPicker(row: SettingItem, presets: List<DnsPreset>, onDismiss: () -> Unit, saveProfile: ((String) -> Unit)? = null) {
    val current = remember(row) { row.resolverValue() }
    val standalone = current.bootstrap != null
    val secondary = row.key == DnsSettings.SECONDARY
    var editing by rememberSaveable { mutableStateOf(false) }
    var query by retain { mutableStateOf("") }
    var pending by remember { mutableStateOf<DnsPreset?>(null) }
    val primary = if (secondary) DnsSettings.endpoint else null
    fun saveSecondary(endpoint: DnsEndpoint?) {
        if (endpoint != null && endpoint == DnsSettings.endpoint) {
            pending = null
            return
        }
        if (endpoint != DnsSettings.secondary) {
            DnsSettings.secondary = endpoint
            if (DnsSettings.local) DnsSettings.changed()
        }
        onDismiss()
    }
    fun save(text: String, endpoint: DnsEndpoint) {
        if (standalone) {
            if (!validStandaloneEndpoint(endpoint)) return
            if (secondary) return saveSecondary(endpoint)
            if (endpoint != DnsSettings.endpoint) {
                DnsSettings.endpoint = endpoint
                if (DnsSettings.local) DnsSettings.changed()
            }
        } else {
            requireNotNull(saveProfile)(text)
        }
        onDismiss()
    }
    val choice = pending
    if (choice != null) {
        val endpoint = choice.endpoint
        val details = if (standalone) stringResource(R.string.dns_screen_connect_ip, endpoint.bootstrap) else stringResource(R.string.dns_screen_first_only)
        val warning = echChangeWarning(row, current, endpoint.url, endpoint.bootstrap)
        ConfirmDialog(
            stringResource(R.string.dns_screen_use_provider, choice.name),
            "${row.title} · ${row.summary}\n\n${choice.summary}\n${endpoint.url}\n$details\n\n${stringResource(R.string.dns_screen_hosted)}$warning",
            stringResource(R.string.dns_screen_use),
            { pending = null },
        ) {
            // Preserve comments and additional servers, including edits made through the API while the picker was open.
            save(if (standalone) endpoint.url else replaceFirstResolver(row.resolverValue().text, endpoint.url), endpoint)
        }
        return
    }
    if (editing) {
        CustomResolver(row, current, onDismiss = { editing = false }, onSave = ::save)
        return
    }
    val locale = LocalConfiguration.current.locales[0]
    val groups = mapOf(
        DnsPresetGroup.GENERAL to stringResource(R.string.dns_screen_general),
        DnsPresetGroup.CONTROL_D to stringResource(R.string.dns_screen_control_d),
        DnsPresetGroup.COMMUNITY to stringResource(R.string.dns_screen_community),
    )
    val matches = remember(presets, query, locale, primary, standalone) {
        val words = normalizeForSearch(query, locale).trim().split(Regex("\\s+"))
        presets.filter { preset ->
            val text = normalizeForSearch("${groups[preset.group]} ${preset.name} ${preset.summary} ${preset.endpoint.url} ${preset.endpoint.bootstrap}", locale)
            // Profile resolvers have no DNSCrypt transport.
            preset.endpoint != primary && (standalone || !preset.endpoint.dnsCrypt) && words.all { it in text }
        }.groupBy { it.group }
    }
    NekoDialog(onDismiss, row.title, { DialogButton(stringResource(android.R.string.cancel), onClick = onDismiss) }) {
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("dns_resolver_search"),
            label = { Text(stringResource(R.string.dns_screen_search)) },
            singleLine = true,
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
            trailingIcon = if (query.isBlank()) {
                null
            } else {
                (
                    {
                        IconButton({ query = "" }) {
                            Icon(painterResource(R.drawable.ic_close), stringResource(androidx.appcompat.R.string.abc_searchview_description_clear))
                        }
                    }
                    )
            },
        )
        key(query) {
            LazyColumn(Modifier.testTag("dns_resolver_choices")) {
                if (secondary && current.first != null && query.isBlank()) {
                    item {
                        SettingRow(
                            stringResource(R.string.dns_secondary_disable),
                            null,
                            painterResource(R.drawable.ic_close),
                            { saveSecondary(null) },
                            Modifier.testTag("dns_secondary_disable"),
                        )
                    }
                }
                if (query.isBlank() || matches.isEmpty()) {
                    item {
                        SettingRow(
                            stringResource(R.string.dns_screen_custom),
                            current.first?.substringBefore('?')?.substringBefore('#'),
                            painterResource(R.drawable.ic_edit),
                            { editing = true },
                            Modifier.testTag("dns_resolver_custom"),
                        )
                    }
                }
                if (matches.isEmpty()) item { Text(stringResource(R.string.dns_screen_no_results), Modifier.padding(24.dp)) }
                groups.forEach { (group, title) ->
                    val choices = matches[group] ?: return@forEach
                    item { SectionHeader(title) }
                    items(choices) { preset ->
                        val selected = current.matches(preset)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(selected, role = Role.RadioButton) { pending = preset }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected, onClick = null)
                            Column(Modifier.padding(start = 16.dp)) {
                                Text(preset.name, style = MaterialTheme.typography.titleMedium)
                                Text(preset.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun echChangeWarning(row: SettingItem, current: ResolverValue, url: String?, bootstrap: String, relay: String? = null): String {
    if (url == current.first && relay == current.relay && (current.bootstrap == null || bootstrap == current.bootstrap)) return ""
    val role = DnsEchRole.entries.firstOrNull { it.resolverKey == row.key } ?: return ""
    val store = DataStore.configurationStore
    return when {
        role == DnsEchRole.SECONDARY && store.getString(DnsEchRole.PRIMARY.key) != null -> "\n\n" + stringResource(R.string.dns_ech_fallback)
        store.getString(role.key) != null -> "\n\n" + stringResource(R.string.dns_ech_change)
        else -> ""
    }
}

@Composable
private fun CustomResolver(row: SettingItem, current: ResolverValue, onDismiss: () -> Unit, onSave: (String, DnsEndpoint) -> Unit) {
    val standalone = current.bootstrap != null
    // Resolver URLs can contain tokens. Keep edits across rotation without putting them in saved state.
    var text by retain { mutableStateOf(current.text) }
    var bootstrap by retain { mutableStateOf(current.bootstrap.orEmpty()) }
    var relay by retain { mutableStateOf(current.relay.orEmpty()) }
    var relayBootstrap by retain { mutableStateOf(current.relayBootstrap.orEmpty()) }
    val invalidLine = remember(text) { if (standalone) null else invalidResolverLine(text) }
    // A DNSCrypt stamp carries its address. Only a separate relay turns DoH into Oblivious DoH.
    val stamp = remember(text) { if (standalone) dnsCryptStamp(text.trim()) else null }
    val dnsCrypt = text.trim().startsWith(DNSCRYPT_SCHEME)
    val relayUrl = relay.trim().takeUnless { dnsCrypt || it.isEmpty() }
    val candidate = DnsEndpoint(
        text.trim(),
        stamp?.host ?: bootstrap.trim(),
        relayUrl,
        relayBootstrap.trim().takeUnless { relayUrl == null || it.isEmpty() },
    )
    val duplicate = row.key == DnsSettings.SECONDARY && candidate == DnsSettings.endpoint
    val valid = if (standalone) !duplicate && validStandaloneEndpoint(candidate) else invalidLine == null
    NekoDialog(onDismiss, row.title, {
        DialogButton(stringResource(android.R.string.cancel), onClick = onDismiss)
        DialogButton(stringResource(android.R.string.ok), valid) { onSave(text, candidate) }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Text(if (!standalone && firstResolver(text) == "local") stringResource(R.string.dns_screen_system) else row.summary.orEmpty(), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                text,
                { text = it },
                Modifier.fillMaxWidth().padding(top = 12.dp).testTag("dns_resolver_address"),
                singleLine = standalone,
                minLines = if (standalone) 1 else 4,
                maxLines = if (standalone) 1 else 10,
                label = { Text(stringResource(if (standalone) R.string.dns_screen_url else R.string.dns_screen_servers)) },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (standalone) KeyboardType.Uri else KeyboardType.Text),
                isError = invalidLine != null,
                supportingText = {
                    val hint = when (invalidLine) {
                        null -> stringResource(if (standalone) R.string.dns_screen_url_hint else R.string.dns_screen_servers_hint)
                        0 -> stringResource(R.string.dns_screen_missing)
                        else -> stringResource(R.string.dns_screen_invalid_line, invalidLine)
                    }
                    Text(hint)
                },
            )
            if (standalone && dnsCrypt) {
                Text(
                    if (stamp != null) stringResource(R.string.dns_dnscrypt_address, stamp.host, stamp.port) else stringResource(R.string.dns_dnscrypt_invalid),
                    Modifier.padding(top = 8.dp).testTag("dns_dnscrypt_address"),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (standalone && !dnsCrypt) {
                OutlinedTextField(
                    bootstrap,
                    { bootstrap = it },
                    Modifier.fillMaxWidth().padding(top = 8.dp).testTag("dns_resolver_bootstrap"),
                    singleLine = true,
                    label = { Text(stringResource(R.string.dns_screen_bootstrap)) },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                    supportingText = { Text(stringResource(R.string.dns_screen_bootstrap_hint)) },
                )
                ObliviousRelayFields(relay, { relay = it }, relayBootstrap, { relayBootstrap = it })
            }
            if (standalone && !valid && text.isNotBlank() && candidate.bootstrap.isNotBlank()) {
                Text(stringResource(if (duplicate) R.string.dns_secondary_duplicate else R.string.dns_screen_invalid_endpoint), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            val warning = echChangeWarning(row, current, firstResolver(text), candidate.bootstrap, candidate.relay)
            Text(stringResource(R.string.dns_screen_hosted) + warning, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ObliviousRelayFields(relay: String, onRelay: (String) -> Unit, bootstrap: String, onBootstrap: (String) -> Unit) {
    OutlinedTextField(
        relay,
        onRelay,
        Modifier.fillMaxWidth().padding(top = 8.dp).testTag("dns_resolver_relay"),
        singleLine = true,
        label = { Text(stringResource(R.string.dns_odoh_relay)) },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        supportingText = { Text(stringResource(R.string.dns_odoh_relay_hint)) },
    )
    if (relay.isBlank()) return
    OutlinedTextField(
        bootstrap,
        onBootstrap,
        Modifier.fillMaxWidth().padding(top = 8.dp).testTag("dns_resolver_relay_bootstrap"),
        singleLine = true,
        label = { Text(stringResource(R.string.dns_odoh_relay_bootstrap)) },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
    )
    Text(stringResource(R.string.dns_odoh_disclosure), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
}
