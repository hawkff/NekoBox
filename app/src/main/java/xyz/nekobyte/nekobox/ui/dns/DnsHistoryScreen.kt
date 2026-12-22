package xyz.nekobyte.nekobox.ui.dns

import android.util.LruCache
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsFailure
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsHistoryEntry
import xyz.nekobyte.nekobox.ui.compose.DayDial
import xyz.nekobyte.nekobox.ui.compose.EventHorizon
import xyz.nekobyte.nekobox.ui.compose.HistoryGroupRow
import xyz.nekobyte.nekobox.ui.compose.HistoryRow
import xyz.nekobyte.nekobox.ui.compose.HistorySearch
import xyz.nekobyte.nekobox.ui.compose.HistoryTabs
import xyz.nekobyte.nekobox.ui.compose.HistoryWindow
import xyz.nekobyte.nekobox.ui.compose.OwnerIcon
import xyz.nekobyte.nekobox.ui.compose.Plate
import xyz.nekobyte.nekobox.ui.compose.horizonColors
import java.text.DateFormat
import java.util.Date

internal enum class HistoryFilter(val label: Int) {
    ALL(R.string.dns_history_all),
    BLOCKED(R.string.dns_history_blocks),
    ERRORS(R.string.dns_history_errors),
}

internal class HistoryRequest(val filter: HistoryFilter, val failure: DnsFailure? = null)

internal enum class HistoryView(val label: Int) {
    QUERIES(R.string.dns_history_queries),
    APPS(R.string.dns_history_apps),
    DOMAINS(R.string.dns_history_domains),
}

// Keep a shared UID together. Never assign its traffic to one of the packages or to a later install.
internal data class HistoryGroup(val name: String, val uid: Int? = null)

private fun DnsHistoryEntry.group(view: HistoryView) = if (view == HistoryView.APPS) HistoryGroup(packages, uid) else HistoryGroup(domain)

internal class HistoryResults(
    snapshot: DnsHistory.Snapshot,
    query: String,
    filter: HistoryFilter,
    view: HistoryView,
    group: HistoryGroup?,
    slot: Int? = null,
) {
    private val term = query.trim()
    private val found = snapshot.entries.filter { entry ->
        (group == null || entry.group(view) == group) && (
            term.isEmpty() || entry.domain.contains(term, true) || entry.alias.contains(term, true) || entry.packages.contains(term, true) ||
                entry.rule.contains(term, true) || entry.type.equals(term, true) || snapshot.sources[entry.source]?.contains(term, true) == true ||
                (entry.uid >= 0 && entry.uid.toString() == term)
            )
    }

    /** The whole day of what was found, whichever half hour is picked. */
    val dial = DayDial.of(found, { it.time }) { if (filter == HistoryFilter.ERRORS) it.failed else it.blocked }
    private val matches = if (slot == null) found else found.filter { DayDial.slot(it.time) == slot }
    val total = matches.size.toLong()
    val blocked = matches.count { it.blocked }.toLong()
    val failures = matches.count { it.failed }.toLong()
    val rows = when (filter) {
        HistoryFilter.ALL -> matches
        HistoryFilter.BLOCKED -> matches.filter { it.blocked }
        HistoryFilter.ERRORS -> matches.filter { it.failed }
    }
    val groups = if (view == HistoryView.QUERIES || group != null) {
        emptyList()
    } else {
        rows.groupingBy { it.group(view) }.eachCount().entries.sortedByDescending { it.value }
    }
}

@Composable
internal fun DnsHistoryScreen(state: DnsHistory.Snapshot?, request: HistoryRequest, close: () -> Unit) {
    var group by remember(state?.epochId) { mutableStateOf<HistoryGroup?>(null) }
    val title = if (state != null && state.hours == null) R.string.dns_history_activity else R.string.dns_history_view
    HistoryWindow(stringResource(title), { if (group != null) group = null else close() }) {
        if (state == null) CircularProgressIndicator() else key(state.epochId) { HistoryList(state, request, group) { group = it } }
    }
}

@Composable
internal fun HistoryList(state: DnsHistory.Snapshot, request: HistoryRequest, group: HistoryGroup?, now: Long = System.currentTimeMillis(), select: (HistoryGroup?) -> Unit) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(request.filter) }
    var view by remember { mutableStateOf(HistoryView.QUERIES) }
    var slot by remember { mutableStateOf<Int?>(null) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    val icons = remember { LruCache<String, ImageBitmap>(48) }
    // Names must not reach the saved lazy list keys, so each group moves under a number.
    val ids = remember { HashMap<HistoryGroup, Int>() }
    val saved = state.hours != null
    val results by key(view, group) {
        produceState<HistoryResults?>(null, state.entries, state.sources, query, filter, slot) {
            value = withContext(Dispatchers.Default) { HistoryResults(state, query, filter, view, group, slot) }
        }
    }
    LaunchedEffect(group, state.entries) {
        if (group != null && state.entries.none { it.group(view) == group }) select(null)
    }
    val list = rememberLazyListState()
    val detail = rememberLazyListState()
    LaunchedEffect(query, filter, view) { list.scrollToItem(0) }
    LaunchedEffect(group, query, filter) { if (group != null) detail.scrollToItem(0) }
    val result = results
    val counts = if (saved) longArrayOf(result?.total ?: 0, result?.blocked ?: 0, result?.failures ?: 0) else state.counts.run { longArrayOf(total, blocked, failures) }
    LazyColumn(Modifier.fillMaxSize(), state = if (group == null) list else detail) {
        item(key = "dial") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (filter == HistoryFilter.ERRORS && request.failure != null) FailureDetails(request.failure, date)
                if (group != null) Text(group.label(), style = MaterialTheme.typography.titleMedium)
                EventHorizon(
                    result?.dial ?: DayDial.EMPTY,
                    counts[filter.ordinal].toInt(),
                    stringResource(if (filter == HistoryFilter.ALL) R.string.dns_history_queries else filter.label),
                    stringResource(R.string.dns_history_counts, counts[1], counts[0]),
                    slot,
                    if (saved) ({ slot = it }) else null,
                    newest = state.entries.firstOrNull { it.blocked }?.rowId ?: 0,
                    now = now,
                    marked = if (filter == HistoryFilter.ERRORS) MaterialTheme.colorScheme.error else null,
                )
                Outcomes(counts, filter.takeIf { saved }) { filter = it }
                if (saved) {
                    HistorySearch(query, R.string.dns_history_search) { query = it }
                } else {
                    Text(stringResource(R.string.dns_history_off), style = MaterialTheme.typography.bodyMedium)
                }
                if (state.counts.unavailable) Text(stringResource(R.string.dns_history_unavailable), color = MaterialTheme.colorScheme.error)
            }
        }
        if (!saved) return@LazyColumn
        if (group == null) item(key = "tabs") { HistoryTabs(HistoryView.entries.map { it.label }, view.ordinal) { view = HistoryView.entries[it] } }
        if (result == null) return@LazyColumn
        if (result.rows.isEmpty()) {
            if (!state.counts.unavailable) item(key = "empty") { Text(stringResource(R.string.dns_history_empty), Modifier.animateItem().padding(16.dp)) }
        } else if (result.groups.isNotEmpty()) {
            val most = result.groups.first().value
            items(result.groups, key = { ids.getOrPut(it.key) { -1 - ids.size } }) { (key, count) ->
                HistoryGroupRow(key.label(), count, most, { select(key) }, Modifier.animateItem()) {
                    if (key.uid == null) Plate(R.drawable.ic_domain, MaterialTheme.colorScheme.onSurfaceVariant) else OwnerIcon(key.name, key.uid, icons)
                }
            }
        } else {
            // New queries arrive at the front. Keep expanded rows stable without saving names in lazy list keys.
            items(result.rows, key = { it.rowId }) { row -> QueryRow(row, state.sources[row.source], date, Modifier.animateItem()) }
        }
    }
}

@Composable
private fun HistoryGroup.label() = when {
    uid == null -> name
    uid < 0 -> stringResource(R.string.dns_history_unknown)
    name.isEmpty() -> "UID $uid"
    else -> "$name · UID $uid"
}

@Composable
private fun Outcomes(counts: LongArray, selected: HistoryFilter?, select: (HistoryFilter) -> Unit) = FlowRow(Modifier.fillMaxWidth().selectableGroup(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
    for (option in HistoryFilter.entries) {
        val tone = when (option) {
            HistoryFilter.ALL -> MaterialTheme.colorScheme.primary
            HistoryFilter.BLOCKED -> horizonColors().marked
            HistoryFilter.ERRORS -> MaterialTheme.colorScheme.error
        }
        FilterChip(
            selected == option,
            { select(option) },
            {
                Text(stringResource(option.label))
                Text(counts[option.ordinal].toString(), Modifier.padding(start = 6.dp), fontWeight = FontWeight.Bold)
            },
            enabled = selected != null,
            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = tone.copy(alpha = 0.14f), selectedLabelColor = tone),
            border = FilterChipDefaults.filterChipBorder(selected != null, selected == option, selectedBorderColor = tone, selectedBorderWidth = 1.dp),
        )
    }
}

@Composable
private fun QueryRow(row: DnsHistoryEntry, list: String?, date: DateFormat, modifier: Modifier) {
    val (decision, icon, tone) = when {
        row.failed -> Triple(R.string.dns_history_error, R.drawable.ic_warning, MaterialTheme.colorScheme.error)
        row.rewritten -> Triple(R.string.dns_history_rewritten, R.drawable.ic_alt_route, MaterialTheme.colorScheme.primary)
        row.blocked -> Triple(R.string.dns_history_blocked, R.drawable.ic_block, horizonColors().marked)
        else -> Triple(R.string.dns_history_allowed, R.drawable.ic_check, MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val owner = row.group(HistoryView.APPS).label()
    HistoryRow(row.domain, "${stringResource(decision)} · ${row.type}", tone, "${date.format(Date(row.time))} · ${row.packages.ifEmpty { owner }}", icon, modifier) {
        if (row.packages.isNotEmpty()) Text(owner, style = MaterialTheme.typography.bodyMedium)
        if (row.failed) {
            FailureDetails(row.failure, date)
        } else {
            val source = list ?: if (row.source.isEmpty()) stringResource(R.string.dns_history_no_rule) else dnsSourceName(row.source)
            Text(source, style = MaterialTheme.typography.bodyMedium)
        }
        if (row.alias.isNotEmpty()) Text("CNAME → ${row.alias}", style = MaterialTheme.typography.bodyMedium)
        if (row.rule.isNotEmpty()) Text(stringResource(R.string.dns_matched_rule, row.rule), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun DnsFailure.locationLabel() = stringResource(
    when (location) {
        "primary" -> R.string.dns_history_primary
        "secondary" -> R.string.dns_secondary
        "filter" -> R.string.dns_screen_filter
        "captive" -> R.string.dns_captive_title
        else -> R.string.dns_history_profile
    },
)

@Composable
private fun FailureDetails(failure: DnsFailure?, date: DateFormat) {
    if (failure != null) Text("${failure.locationLabel()} · ${date.format(Date(failure.time))}", style = MaterialTheme.typography.titleSmall)
    val help = when (failure?.reason) {
        "timeout" -> R.string.dns_history_timeout
        "servfail" -> R.string.dns_history_servfail
        "certificate" -> R.string.dns_history_certificate
        "aliases" -> R.string.dns_history_aliases
        "rewrite" -> R.string.dns_history_rewrite
        "exchange" -> R.string.dns_history_exchange
        else -> R.string.dns_history_unspecified
    }
    Text(stringResource(help), style = MaterialTheme.typography.bodyMedium)
}
