package xyz.nekobyte.nekobox.ui.dns

import android.view.WindowManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsHistoryEntry
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DnsHistoryControls(highlighted: Boolean) {
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<DnsHistory.Snapshot?>(null) }
    var busy by remember { mutableStateOf(false) }
    var readError by remember { mutableStateOf(false) }
    var writeError by remember { mutableStateOf(false) }
    var inspect by remember { mutableStateOf(false) }
    var retention by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }

    LaunchedEffect(owner, busy, inspect) {
        if (busy) return@LaunchedEffect
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var nextPrune = 0L
            try {
                while (isActive) {
                    try {
                        val now = android.os.SystemClock.elapsedRealtime()
                        snapshot = DnsHistory.snapshot(inspect, now >= nextPrune)
                        if (now >= nextPrune && snapshot?.counts?.unavailable != true) nextPrune = now + 60_000
                        readError = false
                        if (snapshot?.hours == null) inspect = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        snapshot = null
                        inspect = false
                        readError = true
                    }
                    delay(2000)
                }
            } finally {
                snapshot = null
            }
        }
    }

    fun change(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
                writeError = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                writeError = true
            } finally {
                busy = false
            }
        }
    }

    val state = snapshot
    val counts = state?.counts
    val hours = state?.hours
    val enabled = hours != null
    Column {
        SectionHeader(stringResource(R.string.dns_history_activity))
        if (counts != null) {
            val summary = stringResource(R.string.dns_history_session) + if (counts.dropped > 0) {
                "\n" + stringResource(R.string.dns_history_dropped, counts.dropped)
            } else {
                ""
            }
            SettingRow(
                stringResource(R.string.dns_history_counts, counts.blocked, counts.total),
                summary,
                painterResource(R.drawable.ic_data_usage),
                null,
            )
        }
        if (counts != null && counts.failures > 0) {
            Text(stringResource(R.string.dns_resolver_errors, counts.failures), Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
        }
        if (readError || writeError || counts?.unavailable == true) {
            Text(
                stringResource(R.string.dns_history_unavailable),
                Modifier.padding(start = 56.dp, end = 16.dp, top = 8.dp),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        SwitchRow(
            stringResource(R.string.dns_history_save),
            stringResource(R.string.dns_history_privacy),
            painterResource(R.drawable.ic_lock),
            enabled,
            { change { DnsHistory.setEnabled(it) } },
            enabled = state != null && !busy,
            highlighted = highlighted,
        )
        if (hours != null) {
            SettingRow(
                stringResource(R.string.dns_history_retention),
                retentionLabel(hours),
                painterResource(R.drawable.ic_timelapse),
                { retention = true },
                enabled = !busy,
            )
            SettingRow(
                stringResource(R.string.dns_history_view),
                null,
                painterResource(R.drawable.ic_manage_search),
                { inspect = true },
                enabled = !busy,
            )
        }
        if (enabled || readError || writeError) {
            SettingRow(
                stringResource(if (readError) R.string.dns_history_stop else R.string.dns_history_clear),
                null,
                painterResource(R.drawable.ic_delete_sweep),
                { clear = true },
                enabled = !busy,
            )
        }
    }
    if (retention && hours != null) {
        val options = listOf(1, 6, 24)
        ChoiceDialog(
            stringResource(R.string.dns_history_retention),
            options.map { ChoiceRow(retentionLabel(it)) },
            options.indexOf(hours),
            { retention = false },
        ) { index ->
            retention = false
            change { DnsHistory.setRetention(options[index]) }
        }
    }
    if (clear) {
        val label = stringResource(if (readError) R.string.dns_history_stop else R.string.dns_history_clear)
        ConfirmDialog(label, stringResource(R.string.dns_history_confirm), label, { clear = false }) {
            change { if (readError) DnsHistory.setEnabled(false) else DnsHistory.clear() }
        }
    }
    if (inspect && state != null) HistoryDialog(state) { inspect = false }
}

@Composable
private fun retentionLabel(hours: Int) = stringResource(
    when (hours) {
        1 -> R.string.dns_history_hour
        6 -> R.string.dns_history_six_hours
        else -> R.string.dns_history_day
    },
)

@Composable
private fun HistoryDialog(state: DnsHistory.Snapshot, close: () -> Unit) {
    NekoDialog(close, stringResource(R.string.dns_history_view), { DialogButton(stringResource(R.string.close), onClick = close) }) {
        val view = LocalView.current
        DisposableEffect(view) {
            (view.parent as? DialogWindowProvider)?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose {}
        }
        var query by remember { mutableStateOf("") }
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            singleLine = true,
            label = { Text(stringResource(R.string.dns_history_search)) },
        )
        var blockedOnly by remember { mutableStateOf(false) }
        FilterChip(
            blockedOnly,
            { blockedOnly = !blockedOnly },
            { Text(stringResource(R.string.dns_history_blocked_only)) },
            Modifier.padding(horizontal = 24.dp),
        )
        val rows = remember(state.entries, state.sources, blockedOnly, query) {
            val term = query.trim()
            state.entries.filter { entry ->
                (!blockedOnly || entry.blocked) && (
                    term.isEmpty() || entry.domain.contains(term, true) ||
                        entry.alias.contains(term, true) || entry.packages.contains(term, true) || entry.rule.contains(term, true) ||
                        entry.type.equals(term, true) || state.sources[entry.source]?.contains(term, true) == true
                    )
            }
        }
        val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            if (rows.isEmpty()) {
                item {
                    val message = if (state.counts.unavailable) R.string.dns_history_unavailable else R.string.dns_history_empty
                    Text(stringResource(message), Modifier.padding(vertical = 12.dp))
                }
            }
            items(rows) { row ->
                HistoryRow(row, state.sources[row.source], date)
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun HistoryRow(row: DnsHistoryEntry, list: String?, date: DateFormat) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Text(row.domain, style = MaterialTheme.typography.titleMedium)
        val error = row.source == "resolver_error"
        val decision = stringResource(
            when {
                error -> R.string.dns_history_error
                row.rewritten -> R.string.dns_history_rewritten
                row.blocked -> R.string.dns_history_blocked
                else -> R.string.dns_history_allowed
            },
        )
        val source = list ?: if (error || row.source.isEmpty()) "" else dnsSourceName(row.source)
        Text(
            if (source.isEmpty()) decision else "$decision · $source",
            color = if (row.blocked || error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge,
        )
        if (row.alias.isNotEmpty()) Text("CNAME → ${row.alias}", style = MaterialTheme.typography.bodyMedium)
        if (row.rule.isNotEmpty()) Text(stringResource(R.string.dns_matched_rule, row.rule), style = MaterialTheme.typography.bodyMedium)
        val owner = when {
            row.packages.isNotEmpty() -> row.packages
            row.uid >= 0 -> "UID ${row.uid}"
            else -> stringResource(R.string.dns_history_unknown)
        }
        Text(
            "${date.format(Date(row.time))} · ${row.type} · $owner",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
