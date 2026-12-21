package xyz.nekobyte.nekobox.ui

import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.firewall.FirewallEvent
import xyz.nekobyte.nekobox.firewall.FirewallHistory
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import java.text.DateFormat
import java.util.Date

internal enum class FirewallHistoryView(val label: Int) {
    CONNECTIONS(R.string.firewall_history_connections),
    APPS(R.string.dns_history_apps),
    DOMAINS(R.string.dns_history_domains),
    ADDRESSES(R.string.firewall_history_addresses),
    REASONS(R.string.firewall_history_reasons),
}

private val FIREWALL_REASON_LABELS = mapOf(
    "app" to R.string.firewall_reason_app,
    "new" to R.string.firewall_reason_new,
    "wifi" to R.string.firewall_reason_wifi,
    "mobile" to R.string.firewall_reason_mobile,
    "isolate" to R.string.firewall_reason_isolate,
    "lockdown" to R.string.firewall_reason_lockdown,
    "unknown" to R.string.firewall_reason_unknown,
    "locked" to R.string.firewall_reason_locked,
    "background" to R.string.firewall_reason_background,
    "dns" to R.string.firewall_reason_dns,
    "http" to R.string.firewall_reason_http,
    "udp" to R.string.firewall_reason_udp,
    "route" to R.string.firewall_reason_route,
)

// Keep a shared UID together. Never assign its traffic to one of the packages or to a later install.
internal data class FirewallHistoryGroup(val view: FirewallHistoryView, val name: String, val uid: Int? = null)

private fun FirewallEvent.group(view: FirewallHistoryView) = when (view) {
    FirewallHistoryView.CONNECTIONS -> null
    FirewallHistoryView.APPS -> FirewallHistoryGroup(view, packages, uid)
    FirewallHistoryView.DOMAINS -> FirewallHistoryGroup(view, domain)
    FirewallHistoryView.ADDRESSES -> FirewallHistoryGroup(view, ip)
    FirewallHistoryView.REASONS -> FirewallHistoryGroup(view, reason)
}

/** The saved denials matching [query] within [group], and their counts per [view] group, largest first. */
internal class FirewallHistoryResults(
    entries: List<FirewallEvent>,
    query: String,
    view: FirewallHistoryView,
    group: FirewallHistoryGroup?,
    reasons: Map<String, String>,
) {
    private val term = query.trim()
    val rows = entries.filter { entry ->
        (group == null || entry.group(group.view) == group) && (
            term.isEmpty() || entry.domain.contains(term, true) || entry.ip.contains(term, true) || entry.packages.contains(term, true) ||
                entry.reason.equals(term, true) || reasons[entry.reason]?.contains(term, true) == true ||
                entry.port.toString() == term || (entry.uid >= 0 && entry.uid.toString() == term)
            )
    }
    val groups = if (view == FirewallHistoryView.CONNECTIONS || group != null) {
        emptyList()
    } else {
        rows.groupingBy { checkNotNull(it.group(view)) }.eachCount().entries.sortedByDescending { it.value }
    }
}

/** The history's consent switch and entries for the Firewall screen's scrolling column. */
@Composable
internal fun FirewallActivityLog() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    val main = LocalActivity.current as? MainActivity
    val owner = LocalLifecycleOwner.current
    val state by DataStore.serviceStates.collectAsState()
    var gap by remember(saved, state) { mutableStateOf(false) }

    LaunchedEffect(owner, main, saved, state) {
        if (saved != true || !state.connected || main == null) return@LaunchedEffect
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive && !gap) {
                val service = main.connection.service
                gap = withContext(Dispatchers.IO) { runCatching { service?.firewallHistoryFailed == true }.getOrDefault(false) }
                if (!gap) delay(5000)
            }
        }
    }

    LaunchedEffect(busy) {
        if (busy) return@LaunchedEffect
        saved = try {
            FirewallHistory.saved()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
            null
        }
    }

    fun change(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
                failed = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }

    // A rule made from a denial starts with its app, domain or address, as one from the connections list does.
    val rule = { extra: String, value: String -> context.startActivity(Intent(context, RouteSettingsActivity::class.java).putExtra(extra, value)) }
    val unreadable = saved != true
    Column {
        SectionHeader(stringResource(R.string.firewall_history))
        SwitchRow(
            stringResource(R.string.firewall_history_save),
            stringResource(R.string.firewall_history_privacy),
            painterResource(R.drawable.ic_lock),
            saved == true,
            { change { FirewallHistory.setEnabled(it) } },
            enabled = saved != null && !busy,
        )
        if (saved == true) {
            SettingRow(
                stringResource(R.string.firewall_history_view),
                null,
                painterResource(R.drawable.ic_manage_search),
                { viewing = true },
                enabled = !busy,
            )
        }
        if (saved == true || failed) {
            SettingRow(
                stringResource(if (unreadable) R.string.dns_history_stop else R.string.dns_history_clear),
                null,
                painterResource(R.drawable.ic_delete_sweep),
                { clear = true },
                enabled = !busy,
            )
        }
        if (failed || gap) {
            Text(
                stringResource(if (failed) R.string.firewall_history_unavailable else R.string.firewall_history_gap),
                Modifier.padding(start = 56.dp, end = 16.dp, top = 8.dp),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
    if (clear) {
        val label = stringResource(if (unreadable) R.string.dns_history_stop else R.string.dns_history_clear)
        ConfirmDialog(label, stringResource(R.string.firewall_history_confirm), label, { clear = false }) {
            change { if (unreadable) FirewallHistory.setEnabled(false) else FirewallHistory.clear() }
        }
    }
    if (viewing && saved == true) FirewallHistoryScreen(rule, gap) { viewing = false }
}

@Composable
private fun FirewallHistoryScreen(rule: (String, String) -> Unit, gap: Boolean, close: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    var entries by remember { mutableStateOf<List<FirewallEvent>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var group by remember { mutableStateOf<FirewallHistoryGroup?>(null) }
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                while (isActive) {
                    try {
                        entries = FirewallHistory.entries() ?: return@repeatOnLifecycle close()
                        failed = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        entries = null
                        failed = true
                    }
                    delay(5000)
                }
            } finally {
                // Names and addresses stay in memory only while the screen shows.
                entries = null
            }
        }
    }
    val back = { if (group != null) group = null else close() }
    // Keep the whole window secure from the first frame, and never save search text or names in the activity bundle.
    val properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    Dialog(onDismissRequest = back, properties = properties) {
        Surface(Modifier.fillMaxSize().swipeBack(back), color = MaterialTheme.colorScheme.background) {
            NekoScaffold(stringResource(R.string.firewall_history_view), {}, 0.dp, onUp = back, liveGlass = false) { padding ->
                Box(Modifier.fillMaxSize().padding(padding).imePadding()) {
                    val list = entries
                    when {
                        list != null -> FirewallHistoryList(list, group, rule, gap) { group = it }
                        failed -> Text(stringResource(R.string.firewall_history_unavailable), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                        else -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                }
            }
        }
    }
}

@Composable
private fun FirewallHistoryList(entries: List<FirewallEvent>, group: FirewallHistoryGroup?, rule: (String, String) -> Unit, gap: Boolean, select: (FirewallHistoryGroup?) -> Unit) {
    var query by remember { mutableStateOf("") }
    var view by remember { mutableStateOf(FirewallHistoryView.CONNECTIONS) }
    val reasons = FIREWALL_REASON_LABELS.mapValues { stringResource(it.value) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    // A new view or group starts empty rather than showing the previous one's groups.
    val results by key(view, group) {
        produceState<FirewallHistoryResults?>(null, entries, query) {
            value = withContext(Dispatchers.Default) { FirewallHistoryResults(entries, query, view, group, reasons) }
        }
    }
    LaunchedEffect(group, entries) {
        if (group != null && entries.none { it.group(group.view) == group }) select(null)
    }
    val result = results
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (gap) Text(stringResource(R.string.firewall_history_gap), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                if (group != null) {
                    Text(group.label(reasons), style = MaterialTheme.typography.titleMedium)
                    group.ruleAction()?.let { (label, extra, value) -> TextButton({ rule(extra, value) }) { Text(stringResource(label)) } }
                }
                OutlinedTextField(
                    query,
                    { query = it },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.firewall_history_search)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
                )
                if (result != null) Text(stringResource(R.string.firewall_history_count, result.rows.size), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
            }
        }
        if (group == null) {
            item {
                PrimaryScrollableTabRow(view.ordinal, containerColor = Color.Transparent, edgePadding = 16.dp) {
                    FirewallHistoryView.entries.forEach { tab ->
                        Tab(view == tab, { view = tab }, Modifier.heightIn(min = 48.dp), unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
                            Text(stringResource(tab.label), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
        if (result == null) {
            item { CircularProgressIndicator(Modifier.padding(16.dp)) }
        } else if (result.rows.isEmpty()) {
            item { Text(stringResource(R.string.firewall_history_empty), Modifier.padding(16.dp)) }
        } else if (result.groups.isNotEmpty()) {
            items(result.groups) { (key, count) ->
                Row(Modifier.fillMaxWidth().clickable { select(key) }.heightIn(min = 56.dp).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(key.label(reasons), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text(count.toString(), Modifier.padding(start = 12.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                }
                HorizontalDivider()
            }
        } else {
            // New denials arrive at the front. Keep expanded rows stable without saving names in lazy list keys.
            items(result.rows, key = { it.rowId }) { row ->
                FirewallHistoryRow(row, reasons, date, rule)
                HorizontalDivider()
            }
        }
    }
}

// Only a single package can prefill an app rule: a shared UID's packages cannot be told apart.
private fun FirewallHistoryGroup.ruleAction(): Triple<Int, String, String>? = when {
    name.isEmpty() -> null
    view == FirewallHistoryView.APPS && uid != null && uid >= 0 && ',' !in name -> Triple(R.string.connections_rule_app, RouteSettingsActivity.EXTRA_PACKAGE_NAME, name)
    view == FirewallHistoryView.DOMAINS -> Triple(R.string.connections_rule_domain, RouteSettingsActivity.EXTRA_DOMAIN, name)
    view == FirewallHistoryView.ADDRESSES -> Triple(R.string.connections_rule_ip, RouteSettingsActivity.EXTRA_IP, name)
    else -> null
}

@Composable
private fun FirewallHistoryGroup.label(reasons: Map<String, String>) = when (view) {
    FirewallHistoryView.APPS -> when {
        uid == null || uid < 0 -> stringResource(R.string.dns_history_unknown)
        name.isEmpty() -> "UID $uid"
        else -> "$name · UID $uid"
    }

    FirewallHistoryView.DOMAINS -> name.ifEmpty { stringResource(R.string.firewall_history_no_domain) }

    FirewallHistoryView.ADDRESSES -> name.ifEmpty { stringResource(R.string.firewall_history_no_address) }

    else -> reasons[name] ?: name
}

@Composable
private fun FirewallHistoryRow(row: FirewallEvent, reasons: Map<String, String>, date: DateFormat, rule: (String, String) -> Unit) {
    var expanded by remember(row) { mutableStateOf(false) }
    val status = stringResource(if (expanded) R.string.group_expanded else R.string.group_collapsed)
    val action = stringResource(if (expanded) R.string.section_collapse else R.string.section_expand)
    val app = FirewallHistoryGroup(FirewallHistoryView.APPS, row.packages, row.uid)
    Column(Modifier.fillMaxWidth().semantics { stateDescription = status }.clickable(onClickLabel = action) { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(row.domain.ifEmpty { row.ip.ifEmpty { stringResource(R.string.firewall_history_no_address) } }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more), null)
        }
        val port = listOf(row.network.uppercase(), row.port.takeIf { it > 0 }?.toString().orEmpty()).filter { it.isNotEmpty() }.joinToString(" ")
        Text(listOf(reasons[row.reason] ?: row.reason, port).filter { it.isNotEmpty() }.joinToString(" · "), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        Text("${date.format(Date(row.time))} · ${app.label(reasons)}", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (expanded) {
            if (row.domain.isNotEmpty() && row.ip.isNotEmpty()) Text(row.ip, style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (target in listOf(app, FirewallHistoryGroup(FirewallHistoryView.DOMAINS, row.domain), FirewallHistoryGroup(FirewallHistoryView.ADDRESSES, row.ip))) {
                    target.ruleAction()?.let { (label, extra, value) -> TextButton({ rule(extra, value) }) { Text(stringResource(label)) } }
                }
            }
        }
    }
}
