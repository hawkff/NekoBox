package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BlockedApps
import xyz.nekobyte.nekobox.firewall.AppPolicy
import xyz.nekobyte.nekobox.firewall.FirewallDraft
import xyz.nekobyte.nekobox.firewall.Installation
import xyz.nekobyte.nekobox.firewall.TEMPORARY_ACCESS_MS
import xyz.nekobyte.nekobox.fmt.parseHostsAddress
import xyz.nekobyte.nekobox.ui.compose.AppIcon
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.EditorSwitch
import xyz.nekobyte.nekobox.ui.compose.ListedApp
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.dns.dnsFilterDomain
import java.net.Inet4Address
import java.net.InetAddress

private data class FirewallApp(val app: ListedApp, val siblings: Map<String, Installation>)

private suspend fun firewallApps(pm: PackageManager, ownUid: Int) = withContext(Dispatchers.IO) {
    val packages = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS).filter { info ->
        info.applicationInfo?.let { BlockedApps.eligible(it.uid, ownUid) } == true
    }
    val shared = packages.groupBy { it.applicationInfo!!.uid }.mapValues { (uid, entries) ->
        entries.associate { it.packageName to Installation(uid, it.firstInstallTime) }
    }
    packages.mapNotNull { info ->
        ensureActive()
        if (info.requestedPermissions?.contains(Manifest.permission.INTERNET) != true) return@mapNotNull null
        val app = checkNotNull(info.applicationInfo)
        FirewallApp(ListedApp(app, app.loadLabel(pm).toString()), shared.getValue(app.uid))
    }.sortedBy { it.app.name.lowercase() }
}

@Composable
internal fun FirewallApps(padding: PaddingValues, draft: FirewallDraft, busy: Boolean, save: (suspend () -> Boolean) -> Unit) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<FirewallApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var editing by remember(draft) { mutableStateOf<FirewallApp?>(null) }
    var now by remember(draft) { mutableLongStateOf(System.currentTimeMillis()) }
    val icons = remember { LruCache<String, ImageBitmap>(96) }
    LaunchedEffect(Unit) {
        try {
            apps = firewallApps(context.packageManager, context.applicationInfo.uid)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    LaunchedEffect(draft, now) {
        val next = draft.policy.apps.values.map { it.rule.until }.filter { it > now }.minOrNull() ?: return@LaunchedEffect
        delay((next - System.currentTimeMillis()).coerceAtLeast(1))
        now = System.currentTimeMillis()
    }
    val ordered = remember(apps, draft, now) {
        apps?.groupBy { row ->
            val rule = draft.policy.ruleFor(row.siblings)
            when {
                draft.policy.isNew(row.siblings) -> 3
                rule.temporary(now) -> 2
                row.siblings.keys.any { it in draft.denied } || rule.copy(until = 0) != AppPolicy() -> 1
                else -> 0
            }
        }?.toSortedMap(reverseOrder())?.values?.flatten()
    }
    val visible = remember(ordered, query) {
        ordered?.filter { (app) -> app.name.contains(query, true) || app.packageName.contains(query, true) || app.uid.toString().contains(query) }
    }
    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = padding) {
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                EditorNote(stringResource(R.string.firewall_app_scope))
                EditorField(query, { query = it }, stringResource(R.string.search_apps), clearable = true)
            }
        }
        when {
            failed -> item { Text(stringResource(R.string.firewall_read_failed), Modifier.padding(16.dp)) }

            visible == null -> item { CircularProgressIndicator(Modifier.padding(16.dp)) }

            visible.isEmpty() -> item { Text(stringResource(R.string.app_list_empty), Modifier.padding(16.dp)) }

            else -> items(visible, key = { it.app.packageName }) { row ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !busy) { editing = row }.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(row.app, icons)
                    Column(Modifier.padding(start = 16.dp)) {
                        Text(row.app.name, style = MaterialTheme.typography.titleMedium)
                        Text(row.app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val summary = appRestrictions(draft, row, now)
                        if (summary.isNotEmpty()) Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
    editing?.let { row ->
        AppRuleDialog(row, draft, { editing = null }) { rule, blocked, approve ->
            editing = null
            save {
                val names = if (blocked) draft.denied + row.siblings.keys else draft.denied - row.siblings.keys
                draft.save(draft.policy.withApp(row.siblings, rule, approve), names)
            }
        }
    }
}

@Composable
private fun appRestrictions(draft: FirewallDraft, row: FirewallApp, now: Long): String {
    val rule = draft.policy.ruleFor(row.siblings)
    if (rule.temporary(now)) return stringResource(R.string.firewall_temporary_active)
    if (draft.policy.isNew(row.siblings)) return stringResource(R.string.firewall_pending)
    if (row.siblings.keys.any { it in draft.denied }) return stringResource(R.string.firewall_deny)
    val labels = mutableListOf<String>()
    if (rule.wifi) labels += stringResource(R.string.firewall_wifi)
    if (rule.mobile) labels += stringResource(R.string.firewall_mobile)
    if (rule.isolate) labels += stringResource(R.string.firewall_isolate)
    if (rule.exempt) labels += stringResource(R.string.firewall_exempt)
    return labels.joinToString(" · ")
}

internal fun trustedDestination(raw: String): String? {
    val value = raw.trim()
    val address = parseHostsAddress(value.substringBefore('/'))
    if (address != null) {
        if ('/' !in value) return address
        val bits = value.substringAfter('/').toIntOrNull() ?: return null
        if (bits !in 0..(if (':' in address) 128 else 32)) return null
        // Java returns IPv4 for a mapped IPv6 literal. Its first 96 bits are the mapping prefix.
        if (bits < 96 && ':' in address && InetAddress.getByName(address) is Inet4Address) return null
        return "$address/$bits"
    }
    if ('/' in value || value.all { it.isDigit() || it == '.' } || value.removePrefix("*.").firstOrNull()?.isWhitespace() == true) return null
    val domain = dnsFilterDomain(value.removePrefix("*.")) ?: return null
    return if (value.startsWith("*.")) "*.$domain" else domain
}

@Composable
private fun AppRuleDialog(row: FirewallApp, draft: FirewallDraft, dismiss: () -> Unit, save: (AppPolicy, Boolean, Boolean) -> Unit) {
    val initial = remember { draft.policy.ruleFor(row.siblings) }
    var rule by remember { mutableStateOf(initial) }
    var blocked by remember { mutableStateOf(row.siblings.keys.any { it in draft.denied }) }
    var approve by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(initial.trusted.joinToString("\n")) }
    var temporary by remember { mutableStateOf(initial.temporary(System.currentTimeMillis())) }
    val destinations = remember(text) { text.lineSequence().filter { it.isNotBlank() }.map(::trustedDestination).toList() }
    val valid = !rule.isolate || (null !in destinations && destinations.size <= 256)
    NekoDialog(dismiss, row.app.name, {
        DialogButton(stringResource(android.R.string.cancel), onClick = dismiss)
        DialogButton(stringResource(R.string.firewall_save), enabled = valid) {
            val now = System.currentTimeMillis()
            val until = when {
                !temporary -> 0L
                initial.temporary(now) -> initial.until
                else -> now + TEMPORARY_ACCESS_MS
            }
            val trusted = if (rule.isolate) destinations.filterNotNull().toSet() else emptySet()
            save(rule.copy(trusted = trusted, until = until), blocked, approve)
        }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            EditorNote(row.siblings.keys.joinToString("\n"))
            if (row.siblings.size > 1) EditorNote(stringResource(R.string.firewall_shared))
            if (draft.policy.isNew(row.siblings)) {
                EditorSwitch(stringResource(R.string.firewall_approve), approve, { approve = it })
                if (!approve) EditorNote(stringResource(R.string.firewall_pending))
            }
            EditorSwitch(stringResource(R.string.firewall_deny), blocked, { blocked = it })
            EditorSwitch(stringResource(R.string.firewall_wifi), rule.wifi, { rule = rule.copy(wifi = it) }, enabled = !blocked)
            EditorSwitch(stringResource(R.string.firewall_mobile), rule.mobile, { rule = rule.copy(mobile = it) }, enabled = !blocked)
            EditorSwitch(stringResource(R.string.firewall_isolate), rule.isolate, { rule = rule.copy(isolate = it) }, enabled = !blocked)
            if (rule.isolate) {
                EditorField(
                    text,
                    { text = it },
                    stringResource(R.string.firewall_trusted),
                    helper = stringResource(R.string.firewall_trusted_hint),
                    error = if (valid) null else stringResource(R.string.firewall_trusted_error),
                    lines = 3,
                )
            }
            EditorSwitch(stringResource(R.string.firewall_exempt), rule.exempt, { rule = rule.copy(exempt = it) })
            EditorSwitch(stringResource(R.string.firewall_temporary), temporary, { temporary = it })
            EditorNote(stringResource(R.string.firewall_temporary_hint))
        }
    }
}
