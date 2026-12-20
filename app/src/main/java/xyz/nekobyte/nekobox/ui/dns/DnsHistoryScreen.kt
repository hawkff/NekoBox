package xyz.nekobyte.nekobox.ui.dns

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsFailure
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.dns.DnsHistoryEntry
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.swipeBack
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
) {
    private val term = query.trim()
    private val matches = snapshot.entries.filter { entry ->
        (group == null || entry.group(view) == group) && (
            term.isEmpty() || entry.domain.contains(term, true) || entry.alias.contains(term, true) || entry.packages.contains(term, true) ||
                entry.rule.contains(term, true) || entry.type.equals(term, true) || snapshot.sources[entry.source]?.contains(term, true) == true ||
                (entry.uid >= 0 && entry.uid.toString() == term)
            )
    }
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
    // Keep the entire window secure, including the first frame, and never save search text or names in the activity bundle.
    val properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    var group by remember(state?.epochId) { mutableStateOf<HistoryGroup?>(null) }
    val back = { if (group != null) group = null else close() }
    Dialog(onDismissRequest = back, properties = properties) {
        Surface(Modifier.fillMaxSize().swipeBack(back), color = MaterialTheme.colorScheme.background) {
            val title = if (state != null && state.hours == null) R.string.dns_history_activity else R.string.dns_history_view
            NekoScaffold(stringResource(title), {}, 0.dp, onUp = back, liveGlass = false) { padding ->
                Box(Modifier.fillMaxSize().padding(padding).imePadding()) {
                    if (state == null) {
                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                    } else {
                        key(state.epochId) { HistoryList(state, request, group) { group = it } }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryList(state: DnsHistory.Snapshot, request: HistoryRequest, group: HistoryGroup?, select: (HistoryGroup?) -> Unit) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(request.filter) }
    var view by remember { mutableStateOf(HistoryView.QUERIES) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    val saved = state.hours != null
    val results by key(view, group) {
        produceState<HistoryResults?>(null, state.entries, state.sources, query, filter) {
            value = withContext(Dispatchers.Default) { HistoryResults(state, query, filter, view, group) }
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
    LazyColumn(Modifier.fillMaxSize(), state = if (group == null) list else detail) {
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (filter == HistoryFilter.ERRORS && request.failure != null) FailureDetails(request.failure, date)
                if (group != null) {
                    Text(group.label(), style = MaterialTheme.typography.titleMedium)
                }
                if (saved) {
                    OutlinedTextField(
                        query,
                        { query = it },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.dns_history_search)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
                    )
                    if (result != null) OutcomeBars(result.total, result.blocked, result.failures, filter) { filter = it }
                } else {
                    OutcomeBars(state.counts.total, state.counts.blocked, state.counts.failures, null, null)
                    Text(stringResource(R.string.dns_history_off), style = MaterialTheme.typography.bodyMedium)
                }
                if (state.counts.unavailable) Text(stringResource(R.string.dns_history_unavailable), color = MaterialTheme.colorScheme.error)
            }
        }
        if (!saved) return@LazyColumn
        if (group == null) {
            item {
                PrimaryTabRow(view.ordinal, containerColor = Color.Transparent) {
                    HistoryView.entries.forEach { tab ->
                        Tab(
                            view == tab,
                            { view = tab },
                            Modifier.heightIn(min = 48.dp),
                            unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ) {
                            Text(stringResource(tab.label), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
        if (result == null) {
            item { CircularProgressIndicator(Modifier.padding(16.dp)) }
        } else if (result.rows.isEmpty()) {
            if (!state.counts.unavailable) item { Text(stringResource(R.string.dns_history_empty), Modifier.padding(16.dp)) }
        } else if (result.groups.isNotEmpty()) {
            items(result.groups) { (key, count) ->
                Row(Modifier.fillMaxWidth().clickable { select(key) }.heightIn(min = 56.dp).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(key.label(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text(count.toString(), Modifier.padding(start = 12.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                }
                HorizontalDivider()
            }
        } else {
            // New queries arrive at the front. Keep expanded rows stable without saving names in lazy list keys.
            items(result.rows, key = { it.rowId }) { row ->
                HistoryRow(row, state.sources[row.source], date)
                HorizontalDivider()
            }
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
private fun OutcomeBars(total: Long, blocked: Long, errors: Long, filter: HistoryFilter?, select: ((HistoryFilter) -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
        for (option in HistoryFilter.entries) {
            val count = when (option) {
                HistoryFilter.ALL -> total
                HistoryFilter.BLOCKED -> blocked
                HistoryFilter.ERRORS -> errors
            }
            val selected = filter == option
            val active = if (selected) colors.primary else colors.onSurfaceVariant
            val click = if (select == null) Modifier else Modifier.selectable(selected, role = Role.RadioButton) { select(option) }
            Column(Modifier.weight(1f).then(click).padding(vertical = 8.dp)) {
                Text(stringResource(option.label), color = active, style = MaterialTheme.typography.labelMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(count.toString(), Modifier.weight(1f, fill = false), color = active, style = MaterialTheme.typography.titleLarge)
                    if (selected) Icon(painterResource(R.drawable.ic_check), null, Modifier.padding(start = 4.dp).size(18.dp), tint = active)
                }
                Box(Modifier.fillMaxWidth().height(4.dp).background(colors.outlineVariant)) {
                    val fraction = (count.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth(fraction).height(4.dp).background(active))
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(row: DnsHistoryEntry, list: String?, date: DateFormat) {
    var expanded by remember(row) { mutableStateOf(false) }
    val decision = stringResource(
        when {
            row.failed -> R.string.dns_history_error
            row.rewritten -> R.string.dns_history_rewritten
            row.blocked -> R.string.dns_history_blocked
            else -> R.string.dns_history_allowed
        },
    )
    val status = stringResource(if (expanded) R.string.group_expanded else R.string.group_collapsed)
    val action = stringResource(if (expanded) R.string.section_collapse else R.string.section_expand)
    Column(Modifier.fillMaxWidth().semantics { stateDescription = status }.clickable(onClickLabel = action) { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(row.domain, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more), null)
        }
        val color = when {
            row.failed -> MaterialTheme.colorScheme.error
            row.blocked -> MaterialTheme.colorScheme.onSurface
            else -> MaterialTheme.colorScheme.primary
        }
        Text("$decision · ${row.type}", color = color, style = MaterialTheme.typography.labelLarge)
        val owner = row.group(HistoryView.APPS).label()
        Text("${date.format(Date(row.time))} · $owner", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (expanded) {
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
