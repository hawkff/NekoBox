package xyz.nekobyte.nekobox.ui.dns

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsSnapshot
import xyz.nekobyte.nekobox.dns.DnsSource
import xyz.nekobyte.nekobox.dns.DnsSources
import xyz.nekobyte.nekobox.dns.DnsUpdateFailure
import xyz.nekobyte.nekobox.dns.SourceFailure
import xyz.nekobyte.nekobox.dns.communityLists
import xyz.nekobyte.nekobox.dns.validDnsPublicKey
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorSection
import xyz.nekobyte.nekobox.ui.compose.EditorSwitch
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import java.text.DateFormat
import java.util.Date

internal fun validDnsFilterUrl(value: String): Boolean {
    if (!value.startsWith("https://", ignoreCase = true) || value.startsWith("https:///", ignoreCase = true)) return false
    if (value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return false
    val url = value.toHttpUrlOrNull() ?: return false
    return url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null
}

internal data class DnsFilterListOption(val name: String, val url: String, val saved: DnsSource?) {
    fun matches(query: String) = name.contains(query, ignoreCase = true) || url.contains(query, ignoreCase = true)
    override fun toString() = "DnsFilterListOption($saved)"
}

// Keep the catalog order and the switch in place after the first download.
internal fun dnsFilterCatalog(catalog: List<Pair<String, String>>, sources: List<DnsSource>) = catalog.map { (name, url) ->
    DnsFilterListOption(name, url, sources.firstOrNull { it.url == url && it.verifiedKey == null })
}

private enum class ImportType { FILE, URL }

@Composable
internal fun DnsFilterLists(sources: List<DnsSource>, dismiss: () -> Unit) {
    val catalog = remember(sources) { dnsFilterCatalog(communityLists(), sources) }
    val custom = remember(sources) {
        sources.filterNot { source -> catalog.any { it.saved?.id == source.id } }.map { DnsFilterListOption(it.name, it.url, it) }
    }
    val snapshots = remember(sources) { mutableStateMapOf<String, DnsSnapshot>() }
    LaunchedEffect(sources) {
        for (source in sources) snapshots[source.id] = DnsSources.snapshotStatus(source)
    }
    var query by remember { mutableStateOf("") }
    val saved = custom.filter { it.matches(query.trim()) }
    val community = catalog.filter { it.matches(query.trim()) }
    var details by remember { mutableStateOf<DnsFilterListOption?>(null) }
    var editor by rememberSaveable { mutableStateOf<ImportType?>(null) }
    var removing by remember { mutableStateOf<DnsSource?>(null) }
    var pending by remember { mutableStateOf<Job?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val failed = stringResource(R.string.dns_filter_list_failure)
    fun change(action: suspend () -> Unit) {
        if (pending != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
                if (editor != null) query = ""
                details = null
                editor = null
            } catch (e: Exception) {
                ensureActive()
                failure = (e as? SourceFailure)?.message ?: failed
            } finally {
                pending = null
            }
        }
        pending = job
        job.start()
    }
    fun toggle(option: DnsFilterListOption, enabled: Boolean) = change {
        val source = option.saved
        if (source == null) DnsSources.addUrl(option.name, option.url) else DnsSources.setEnabled(source.id, enabled)
    }

    NekoDialog(dismiss, stringResource(R.string.dns_filter_lists), {
        DialogButton(stringResource(R.string.close), onClick = dismiss)
    }) {
        LazyColumn {
            item {
                Column(Modifier.padding(horizontal = 24.dp)) {
                    EditorNote(stringResource(R.string.dns_filter_download_hint))
                    EditorField(query, { query = it }, stringResource(R.string.dns_filter_search), clearable = true)
                    FlowRow {
                        TextButton({ editor = ImportType.URL }) { Text(stringResource(R.string.dns_filter_add_url)) }
                        TextButton({ editor = ImportType.FILE }) { Text(stringResource(R.string.action_import_file)) }
                    }
                }
            }
            if (saved.isNotEmpty()) {
                item { Column(Modifier.padding(horizontal = 24.dp)) { EditorSection(stringResource(R.string.dns_filter_custom)) } }
                items(saved, key = { it.saved!!.id }) { FilterListRow(it, snapshots[it.saved!!.id], ::toggle) { details = it } }
            }
            if (community.isNotEmpty()) {
                item { Column(Modifier.padding(horizontal = 24.dp)) { EditorSection(stringResource(R.string.dns_filter_community)) } }
                items(community, key = { it.url }) { option ->
                    FilterListRow(option, option.saved?.let { snapshots[it.id] }, ::toggle) { details = option }
                }
            }
            if (saved.isEmpty() && community.isEmpty()) {
                item { EditorNote(stringResource(R.string.dns_filter_no_matches), Modifier.padding(horizontal = 24.dp)) }
            }
        }
    }
    val selected = details
    val source = selected?.saved?.let { savedSource -> sources.firstOrNull { it.id == savedSource.id } }
    val type = editor
    if (type != null) {
        ImportList(type, source, { editor = null }, { failure = failed }, ::change)
    } else if (selected != null) {
        val close = { details = null }
        NekoDialog(close, selected.name, { DialogButton(stringResource(R.string.close), onClick = close) }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
                ListHealth(source, source?.let { snapshots[it.id] })
                EditorNote(selected.url.ifBlank { stringResource(R.string.dns_filter_file) }, Modifier.padding(top = 8.dp))
                if (source == null) {
                    TextButton({ toggle(selected, true) }) { Text(stringResource(R.string.dns_filter_download)) }
                } else {
                    source.verifiedKey?.let { EditorNote(stringResource(R.string.dns_sources_pin_value, it)) }
                    EditorSection(stringResource(R.string.dns_sources_last_success))
                    EditorNote(health(source))
                    source.rewriteCount?.let { EditorNote(stringResource(R.string.dns_sources_rewrite_count, it)) }
                    RewritePermission(source, snapshots[source.id], ::change)
                    IgnoredReasons(source)
                    if (source.url.isNotBlank()) {
                        TextButton({ change { DnsSources.refresh(source.id) } }) { Text(stringResource(R.string.group_update)) }
                    }
                    TextButton({ editor = if (source.url.isBlank()) ImportType.FILE else ImportType.URL }) {
                        Text(stringResource(R.string.dns_filter_edit_new))
                    }
                    TextButton({ removing = source }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
    removing?.let { target ->
        ConfirmDialog(
            null,
            stringResource(R.string.dns_filter_remove, target.name),
            stringResource(R.string.delete),
            { removing = null },
        ) { change { DnsSources.remove(target.id) } }
    }
    pending?.let { job ->
        val cancel = { job.cancel() }
        NekoDialog(cancel, stringResource(R.string.dns_filter_working), { DialogButton(stringResource(android.R.string.cancel), onClick = cancel) }) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp))
        }
    }
    failure?.let { message ->
        val close = { failure = null }
        NekoDialog(close, stringResource(R.string.dns_filter_failure_title), { DialogButton(stringResource(R.string.close), onClick = close) }) {
            EditorNote(message, Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp))
        }
    }
}

@Composable
private fun FilterListRow(option: DnsFilterListOption, snapshot: DnsSnapshot?, toggle: (DnsFilterListOption, Boolean) -> Unit, details: () -> Unit) {
    val enabled = option.saved?.enabled == true
    Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp).toggleable(enabled, role = Role.Switch) { toggle(option, it) }
                .padding(start = 24.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(option.name, style = MaterialTheme.typography.titleMedium)
                ListHealth(option.saved, snapshot)
                if (option.saved == null) {
                    EditorNote(option.url.toHttpUrlOrNull()?.host.orEmpty())
                } else {
                    EditorNote(health(option.saved, showCounts = snapshot == DnsSnapshot.CURRENT))
                    if (option.saved.rewrites) EditorNote(stringResource(R.string.dns_sources_rewrites_allowed))
                }
            }
            Switch(enabled, null)
        }
        IconButton(details) {
            Icon(painterResource(R.drawable.ic_info), stringResource(R.string.dns_filter_details, option.name))
        }
    }
}

@Composable
private fun RewritePermission(source: DnsSource, snapshot: DnsSnapshot?, change: (suspend () -> Unit) -> Unit) {
    var confirming by remember(source) { mutableStateOf(false) }
    val file = source.url.isEmpty()
    val ready = source.supportsRewrites && snapshot == DnsSnapshot.CURRENT
    EditorSwitch(
        stringResource(R.string.dns_sources_allow_rewrites),
        source.rewrites,
        { allow ->
            if (allow) confirming = true else change { DnsSources.setRewrites(source, false) }
        },
        enabled = source.rewrites || ready,
    )
    if (!source.rewrites && !ready && snapshot != null) {
        EditorNote(stringResource(if (file) R.string.dns_sources_rewrite_reimport else R.string.dns_sources_rewrite_update))
    }
    if (confirming) {
        val warning = if (file) {
            stringResource(R.string.dns_sources_rewrite_file, source.name)
        } else {
            stringResource(R.string.dns_sources_rewrite_online, source.name, source.url.toHttpUrlOrNull()?.host.orEmpty())
        }
        ConfirmDialog(
            stringResource(R.string.dns_sources_rewrite_confirm),
            warning,
            stringResource(R.string.dns_editor_allow),
            { confirming = false },
        ) { change { DnsSources.setRewrites(source, true) } }
    }
}

@Composable
private fun ListHealth(source: DnsSource?, snapshot: DnsSnapshot?) {
    val trust = when {
        source?.verifiedKey != null -> R.string.dns_sources_pinned
        source?.url == "" -> R.string.dns_sources_local
        else -> R.string.dns_sources_https_only
    }
    if (source == null) {
        EditorNote(stringResource(trust))
        return
    }
    val status = when (snapshot) {
        DnsSnapshot.CURRENT -> if (source.failure == null) R.string.dns_sources_current else R.string.dns_sources_last_good
        DnsSnapshot.PREVIOUS -> R.string.dns_sources_previous
        DnsSnapshot.MISSING -> R.string.dns_sources_missing
        null -> R.string.dns_sources_checking
    }
    EditorNote(stringResource(R.string.dns_sources_status, stringResource(trust), stringResource(status)))
    val failure = when (source.failure) {
        DnsUpdateFailure.SIGNATURE -> R.string.dns_sources_signature_error
        DnsUpdateFailure.DEPLETED -> R.string.dns_sources_depleted
        DnsUpdateFailure.UPDATE, DnsUpdateFailure.FETCH -> R.string.dns_sources_update_error
        null -> return
    }
    Text(stringResource(failure), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun IgnoredReasons(source: DnsSource) {
    if (source.reasons.isEmpty()) return
    EditorSection(stringResource(R.string.dns_sources_ignored))
    for ((code, count) in source.reasons) {
        val reason = when (code) {
            "exception" -> R.string.dns_sources_reason_exception
            "syntax" -> R.string.dns_sources_reason_syntax
            "modifier" -> R.string.dns_sources_reason_modifier
            "length" -> R.string.dns_sources_reason_length
            "disabled" -> R.string.dns_sources_reason_disabled
            "pattern" -> R.string.dns_sources_reason_pattern
            else -> continue
        }
        EditorNote(stringResource(reason, count))
    }
}

@Composable
private fun health(source: DnsSource, showCounts: Boolean = true): String {
    if (source.updatedAt <= 0 || source.accepted <= 0) return stringResource(R.string.dns_filter_unavailable)
    val date = remember(source.updatedAt) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(source.updatedAt)) }
    if (!showCounts) return stringResource(R.string.dns_sources_success_date, date)
    return stringResource(R.string.dns_filter_health, source.accepted, source.ignored, date)
}

@Composable
private fun ImportList(type: ImportType, source: DnsSource?, dismiss: () -> Unit, unavailable: () -> Unit, change: (suspend () -> Unit) -> Unit) {
    val file = type == ImportType.FILE
    var name by rememberSaveable { mutableStateOf(source?.name.orEmpty()) }
    var url by remember { mutableStateOf(source?.url.orEmpty()) }
    var pinned by rememberSaveable { mutableStateOf(source?.verifiedKey != null) }
    var key by remember { mutableStateOf(source?.verifiedKey.orEmpty()) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) change { DnsSources.addFile(name.trim(), uri) }
    }
    val validUrl = file || validDnsFilterUrl(url.trim())
    val publicKey = key.trim().takeIf { !file && pinned }
    val validKey = publicKey == null || validDnsPublicKey(publicKey)
    NekoDialog(dismiss, stringResource(if (file) R.string.action_import_file else R.string.dns_filter_add_url), {
        DialogButton(stringResource(android.R.string.cancel), onClick = dismiss)
        DialogButton(stringResource(if (file) R.string.dns_filter_pick else R.string.add), name.isNotBlank() && validUrl && validKey) {
            if (file) {
                try {
                    picker.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    unavailable()
                }
            } else {
                change { DnsSources.addUrl(name.trim(), url.trim(), publicKey) }
            }
        }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            if (source != null) EditorNote(stringResource(R.string.dns_filter_copy_hint))
            EditorNote(stringResource(R.string.dns_filter_syntax))
            EditorNote(stringResource(R.string.dns_sources_advanced_syntax), Modifier.padding(top = 8.dp))
            EditorField(name, { name = it }, stringResource(R.string.dns_filter_name))
            if (!file) {
                EditorField(
                    url,
                    { url = it },
                    stringResource(R.string.dns_filter_url),
                    keyboardType = KeyboardType.Uri,
                    error = if (url.isNotBlank() && !validUrl) stringResource(R.string.dns_filter_invalid_url) else null,
                )
                EditorSwitch(stringResource(R.string.dns_sources_require_signature), pinned, { pinned = it })
                if (pinned) {
                    EditorNote(stringResource(R.string.dns_sources_pin_hint))
                    EditorField(
                        key,
                        { key = it },
                        stringResource(R.string.dns_sources_key),
                        keyboardType = KeyboardType.Ascii,
                        error = if (key.isNotEmpty() && !validKey) stringResource(R.string.dns_sources_bad_key) else null,
                    )
                } else {
                    EditorNote(stringResource(R.string.dns_sources_https_only))
                }
            }
        }
    }
}
