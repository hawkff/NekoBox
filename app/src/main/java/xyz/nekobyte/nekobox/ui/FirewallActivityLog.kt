package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.util.LruCache
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
import xyz.nekobyte.nekobox.ui.compose.DayDial
import xyz.nekobyte.nekobox.ui.compose.EventHorizon
import xyz.nekobyte.nekobox.ui.compose.HistoryGroupRow
import xyz.nekobyte.nekobox.ui.compose.HistoryRow
import xyz.nekobyte.nekobox.ui.compose.HistorySearch
import xyz.nekobyte.nekobox.ui.compose.HistoryTabs
import xyz.nekobyte.nekobox.ui.compose.HistoryWindow
import xyz.nekobyte.nekobox.ui.compose.HorizonCard
import xyz.nekobyte.nekobox.ui.compose.OwnerIcon
import xyz.nekobyte.nekobox.ui.compose.Plate
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import xyz.nekobyte.nekobox.ui.compose.horizonColors
import java.text.DateFormat
import java.util.Date

internal enum class FirewallHistoryView(val label: Int) {
    CONNECTIONS(R.string.firewall_history_connections),
    APPS(R.string.dns_history_apps),
    DOMAINS(R.string.dns_history_domains),
    ADDRESSES(R.string.firewall_history_addresses),
    REASONS(R.string.firewall_history_reasons),
}

private val FIREWALL_REASONS = mapOf(
    "app" to (R.string.firewall_reason_app to R.drawable.ic_block),
    "new" to (R.string.firewall_reason_new to R.drawable.ic_apps),
    "wifi" to (R.string.firewall_reason_wifi to R.drawable.ic_router),
    "mobile" to (R.string.firewall_reason_mobile to R.drawable.ic_phonelink_ring),
    "isolate" to (R.string.firewall_reason_isolate to R.drawable.ic_vpn_lock),
    "lockdown" to (R.string.firewall_reason_lockdown to R.drawable.ic_enhanced_encryption),
    "unknown" to (R.string.firewall_reason_unknown to R.drawable.ic_visibility_off),
    "locked" to (R.string.firewall_reason_locked to R.drawable.ic_lock),
    "background" to (R.string.firewall_reason_background to R.drawable.ic_layers),
    "dns" to (R.string.firewall_reason_dns to R.drawable.ic_dns),
    "http" to (R.string.firewall_reason_http to R.drawable.ic_lock_open),
    "udp" to (R.string.firewall_reason_udp to R.drawable.ic_stream),
    "route" to (R.string.firewall_reason_route to R.drawable.ic_alt_route),
)

private fun reasonIcon(reason: String) = FIREWALL_REASONS[reason]?.second ?: R.drawable.ic_block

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
    slot: Int? = null,
) {
    private val term = query.trim()
    private val found = entries.filter { entry ->
        (group == null || entry.group(group.view) == group) && (
            term.isEmpty() || entry.domain.contains(term, true) || entry.ip.contains(term, true) || entry.packages.contains(term, true) ||
                entry.reason.equals(term, true) || reasons[entry.reason]?.contains(term, true) == true ||
                entry.port.toString() == term || (entry.uid >= 0 && entry.uid.toString() == term)
            )
    }

    /** The whole day of what was found, whichever half hour is picked. */
    val dial = DayDial.of(found, { it.time }) { true }
    val rows = if (slot == null) found else found.filter { DayDial.slot(it.time) == slot }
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
            HorizonCard(stringResource(R.string.firewall_history_view), stringResource(R.string.firewall_history_card), null, { viewing = true }, enabled = !busy)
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
    var saved by remember { mutableStateOf<FirewallHistory.Saved?>(null) }
    var failed by remember { mutableStateOf(false) }
    var group by remember { mutableStateOf<FirewallHistoryGroup?>(null) }
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                while (isActive) {
                    try {
                        saved = FirewallHistory.entries(saved) ?: return@repeatOnLifecycle close()
                        failed = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        saved = null
                        failed = true
                    }
                    delay(5000)
                }
            } finally {
                // Names and addresses stay in memory only while the screen shows.
                saved = null
            }
        }
    }
    HistoryWindow(stringResource(R.string.firewall_history_view), { if (group != null) group = null else close() }) {
        val list = saved?.entries
        when {
            list != null -> FirewallHistoryList(list, group, rule, gap) { group = it }
            failed -> Text(stringResource(R.string.firewall_history_unavailable), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
            else -> CircularProgressIndicator()
        }
    }
}

@Composable
internal fun FirewallHistoryList(
    entries: List<FirewallEvent>,
    group: FirewallHistoryGroup?,
    rule: (String, String) -> Unit,
    gap: Boolean,
    now: Long = System.currentTimeMillis(),
    select: (FirewallHistoryGroup?) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var view by remember { mutableStateOf(FirewallHistoryView.CONNECTIONS) }
    var slot by remember { mutableStateOf<Int?>(null) }
    val reasons = FIREWALL_REASONS.mapValues { stringResource(it.value.first) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    val icons = remember { LruCache<String, ImageBitmap>(48) }
    // Names must not reach the saved lazy list keys, so each group moves under a number.
    val ids = remember { HashMap<FirewallHistoryGroup, Int>() }
    // A new view or group starts empty rather than showing the previous one's groups.
    val results by key(view, group) {
        produceState<FirewallHistoryResults?>(null, entries, query, slot) {
            value = withContext(Dispatchers.Default) { FirewallHistoryResults(entries, query, view, group, reasons, slot) }
        }
    }
    LaunchedEffect(group, entries) {
        if (group != null && entries.none { it.group(group.view) == group }) select(null)
    }
    val result = results
    val count = result?.rows?.size ?: 0
    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "dial") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (gap) Text(stringResource(R.string.firewall_history_gap), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                if (group != null) {
                    Text(group.label(reasons), style = MaterialTheme.typography.titleMedium)
                    group.ruleAction()?.let { (label, extra, value) -> TextButton({ rule(extra, value) }) { Text(stringResource(label)) } }
                }
                val total = stringResource(R.string.firewall_history_count, count)
                EventHorizon(result?.dial ?: DayDial.EMPTY, count, stringResource(R.string.dns_history_blocked), total, slot, { slot = it }, newest = entries.firstOrNull()?.rowId ?: 0, now = now)
                HistorySearch(query, R.string.firewall_history_search) { query = it }
            }
        }
        if (group == null) item(key = "tabs") { HistoryTabs(FirewallHistoryView.entries.map { it.label }, view.ordinal) { view = FirewallHistoryView.entries[it] } }
        if (result == null) return@LazyColumn
        if (result.rows.isEmpty()) {
            item(key = "empty") { Text(stringResource(R.string.firewall_history_empty), Modifier.animateItem().padding(16.dp)) }
        } else if (result.groups.isNotEmpty()) {
            val most = result.groups.first().value
            items(result.groups, key = { ids.getOrPut(it.key) { -1 - ids.size } }) { (key, count) ->
                HistoryGroupRow(key.label(reasons), count, most, { select(key) }, Modifier.animateItem()) {
                    when (key.view) {
                        FirewallHistoryView.APPS -> OwnerIcon(key.name, key.uid ?: -1, icons)
                        FirewallHistoryView.REASONS -> Plate(reasonIcon(key.name), horizonColors().marked)
                        else -> Plate(R.drawable.ic_domain, MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else {
            // New denials arrive at the front. Keep expanded rows stable without saving names in lazy list keys.
            items(result.rows, key = { it.rowId }) { row -> DenialRow(row, reasons, date, rule, Modifier.animateItem()) }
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
private fun DenialRow(row: FirewallEvent, reasons: Map<String, String>, date: DateFormat, rule: (String, String) -> Unit, modifier: Modifier) {
    val app = FirewallHistoryGroup(FirewallHistoryView.APPS, row.packages, row.uid)
    val port = listOf(row.network.uppercase(), row.port.takeIf { it > 0 }?.toString().orEmpty()).filter { it.isNotEmpty() }.joinToString(" ")
    HistoryRow(
        row.domain.ifEmpty { row.ip.ifEmpty { stringResource(R.string.firewall_history_no_address) } },
        listOf(reasons[row.reason] ?: row.reason, port).filter { it.isNotEmpty() }.joinToString(" · "),
        horizonColors().marked,
        "${date.format(Date(row.time))} · ${row.packages.ifEmpty { app.label(reasons) }}",
        reasonIcon(row.reason),
        modifier,
    ) {
        if (row.packages.isNotEmpty()) Text(app.label(reasons), style = MaterialTheme.typography.bodyMedium)
        if (row.domain.isNotEmpty() && row.ip.isNotEmpty()) Text(row.ip, style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (target in listOf(app, FirewallHistoryGroup(FirewallHistoryView.DOMAINS, row.domain), FirewallHistoryGroup(FirewallHistoryView.ADDRESSES, row.ip))) {
                target.ruleAction()?.let { (label, extra, value) -> TextButton({ rule(extra, value) }) { Text(stringResource(label)) } }
            }
        }
    }
}
