package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.byteCount
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.GlassHost
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.lastShown
import xyz.nekobyte.nekobox.utils.PackageCache

/** One routed connection as reported by libcore's tracker (see libcore/connections.go). */
data class ConnectionEntry(
    val id: Long,
    val start: Long,
    val end: Long,
    val network: String,
    val destination: String,
    val domain: String,
    val addresses: List<String>,
    val fakeIp: Boolean,
    val packageName: String,
    val uid: Int,
    val rule: String,
    val outbound: String,
    val closeReason: String,
    val upload: Long,
    val download: Long,
) {
    val closed get() = end != 0L

    /** Destination IP without the port, or null when the destination is a domain or fake IP. */
    val ip: String?
        get() = destination.substringBeforeLast(':').removeSurrounding("[", "]")
            .takeIf { domain.isEmpty() && !fakeIp && it.any(Char::isDigit) }

    companion object {
        /** The connections in [json]; JSONException for a report that is not a list of connections. */
        fun parse(json: String): List<ConnectionEntry> {
            val array = JSONArray(json)
            return (0 until array.length()).map { fromJson(array.getJSONObject(it)) }
        }

        private fun fromJson(json: JSONObject) = ConnectionEntry(
            id = json.getLong("id"),
            start = json.getLong("start"),
            end = json.optLong("end", 0L),
            network = json.optString("network"),
            destination = json.optString("destination"),
            domain = json.optString("domain"),
            addresses = json.optJSONArray("addresses")?.let { a -> (0 until a.length()).map(a::getString) } ?: emptyList(),
            fakeIp = json.optBoolean("fakeip", false),
            packageName = json.optString("package"),
            uid = json.optInt("uid", 0),
            rule = json.optString("rule"),
            outbound = json.optString("outbound"),
            closeReason = json.optString("closeReason"),
            upload = json.optLong("upload", 0L),
            download = json.optLong("download", 0L),
        )
    }
}

/** The connections the running service reports, newest first, with closed ones while the user asks for them. */
class ConnectionsFragment : ComposeToolbarFragment() {
    override val title = R.string.menu_connections

    private var showClosed by mutableStateOf(false)

    // Null while the service is not connected.
    private var list by mutableStateOf<ConnectionList?>(null)

    // Whether [list] is what a read brought: until the first, the screen does not say that the service is off.
    private var loaded by mutableStateOf(false)
    private var reads = 0

    // The connection whose rule menu is open, as it was when the menu opened; null for none.
    private var ruleMenu by mutableStateOf<ConnectionEntry?>(null)

    companion object {
        /** Reads the service's connections as JSON (closed ones too when asked); null while it is not connected. */
        internal var read: (MainActivity, includeClosed: Boolean) -> String? = { activity, closed ->
            activity.connection.service?.takeIf { DataStore.serviceState.connected }?.connections(closed)
        }
    }

    @Composable
    override fun Screen(bottomRoom: Dp) {
        // As stored: the local API or a restore can change it while the screen shows.
        val diagnostics by remember { DataStore.configurationStore.flow(Key.CONNECTION_DIAGNOSTICS) { DataStore.connectionDiagnostics } }.collectAsState(DataStore.connectionDiagnostics)
        NekoScaffold(stringResource(title), ::openDrawer, bottomRoom, actions = { glass -> Options(glass, diagnostics) }) { padding ->
            if (loaded) ConnectionsScreen(padding, list, diagnostics, ruleMenu, ::showDetails, { ruleMenu = it }, ::newRule)
        }
    }

    @Composable
    private fun Options(glass: GlassHost?, diagnostics: Boolean) {
        var open by remember { mutableStateOf(false) }
        Box {
            BarButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), { open = true }, glass = glass)
            DropdownMenu(open, { open = false }) {
                CheckItem(R.string.connections_show_closed, showClosed) {
                    open = false
                    showClosed = !showClosed
                    viewLifecycleOwner.lifecycleScope.launch { refresh() }
                }
                CheckItem(R.string.connection_diagnostics, diagnostics) {
                    open = false
                    // From the stored value, which may have changed since the menu was drawn.
                    DataStore.connectionDiagnostics = !DataStore.connectionDiagnostics
                    ServiceReload.changed()
                }
            }
        }
    }

    // A menu item that is on or off: TalkBack reads its state with its name.
    @Composable
    private fun CheckItem(title: Int, checked: Boolean, onClick: () -> Unit) = DropdownMenuItem(
        { Text(stringResource(title)) },
        onClick,
        Modifier.semantics {
            role = Role.Checkbox
            toggleableState = ToggleableState(checked)
        },
        trailingIcon = { Checkbox(checked, null) },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // shortcut: a fixed 1.5 s poll while shown; a push channel is not worth an AIDL callback.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    refresh()
                    delay(1500)
                }
            }
        }
    }

    private suspend fun refresh() {
        val activity = activity as? MainActivity ?: return
        val closed = showClosed
        val turn = ++reads
        val fresh = withContext(Dispatchers.IO) {
            // A report that cannot be read, not a list or a connection without a field it must have, shows as unreadable
            // until the next.
            try {
                val json = read(activity, closed) ?: return@withContext null
                ConnectionList(ConnectionEntry.parse(json).sortedByDescending { it.start }.map { ConnectionRow(it, it.domain.ifEmpty { it.destination }, summary(activity, it)) }, unreadable = false)
            } catch (e: Exception) {
                Logs.w(e)
                ConnectionList(emptyList(), unreadable = true)
            }
        }
        // One begun before Show closed connections was picked can end after the read the pick began.
        if (turn != reads) return
        list = fresh
        loaded = true
    }

    private fun label(entry: ConnectionEntry): String = when {
        entry.packageName.isNotEmpty() -> PackageCache.loadLabel(entry.packageName)
        entry.uid > 0 -> "uid ${entry.uid}"
        else -> "?"
    }

    private fun traffic(context: Context, entry: ConnectionEntry) = "↑\u00A0${context.byteCount(entry.upload)} ↓\u00A0${context.byteCount(entry.download)}"

    private fun summary(context: Context, entry: ConnectionEntry) = listOf(
        label(entry),
        entry.network,
        entry.outbound,
        traffic(context, entry),
        if (entry.closed) context.getString(R.string.connections_closed, entry.closeReason) else "",
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    private fun showDetails(row: ConnectionRow) {
        val entry = row.entry
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(row.title)
            .setMessage(
                getString(
                    R.string.connections_detail,
                    label(entry),
                    entry.destination,
                    entry.addresses.joinToString(", ").ifEmpty { "-" },
                    entry.rule.ifEmpty { "-" },
                    entry.outbound,
                    traffic(requireContext(), entry),
                ),
            )
            .setPositiveButton(R.string.route_add) { _, _ -> chooseRule(entry) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // The choices show on their own: the connection's row may have left the list while its details were open.
    private fun chooseRule(entry: ConnectionEntry) {
        val rules = RuleFrom.entries.filter { it.offered(entry) }
        if (rules.isEmpty()) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.route_add)
            .setItems(rules.map { getString(it.title) }.toTypedArray()) { _, which -> newRule(entry, rules[which]) }
            .show()
    }

    private fun newRule(entry: ConnectionEntry, rule: RuleFrom) {
        ruleMenu = null
        val intent = Intent(requireContext(), RouteSettingsActivity::class.java)
        when (rule) {
            RuleFrom.DOMAIN -> intent.putExtra(RouteSettingsActivity.EXTRA_DOMAIN, entry.domain)
            RuleFrom.IP -> intent.putExtra(RouteSettingsActivity.EXTRA_IP, entry.ip)
            RuleFrom.APP -> intent.putExtra(RouteSettingsActivity.EXTRA_PACKAGE_NAME, entry.packageName)
        }
        startActivity(intent)
    }
}

/** A connection as its row shows it. */
@Immutable
data class ConnectionRow(val entry: ConnectionEntry, val title: String, val summary: String)

/** What the service reported: its connections, or none because they could not be read. */
@Immutable
data class ConnectionList(val rows: List<ConnectionRow>, val unreadable: Boolean)

/** What a new rule made from a connection matches, offered when the connection has it. */
enum class RuleFrom(@StringRes val title: Int) {
    DOMAIN(R.string.connections_rule_domain),
    IP(R.string.connections_rule_ip),
    APP(R.string.connections_rule_app),
    ;

    fun offered(entry: ConnectionEntry) = when (this) {
        DOMAIN -> entry.domain.isNotEmpty()
        IP -> entry.ip != null
        APP -> entry.packageName.isNotEmpty()
    }
}

/**
 * The Connections screen: [list] (null while the service is not connected) under a line with its counts and whether
 * [diagnostics] are collected. A row's tap shows its details; its ⋮ ([ruleMenu]: the connection whose menu is open, as
 * it was when it opened; the menu stays with that connection and makes its rules from it, not from whatever later
 * takes its id) makes a
 * rule from it.
 */
@Composable
fun ConnectionsScreen(
    padding: PaddingValues,
    list: ConnectionList?,
    diagnostics: Boolean,
    ruleMenu: ConnectionEntry?,
    onDetails: (ConnectionRow) -> Unit,
    onRuleMenu: (ConnectionEntry?) -> Unit,
    onRule: (ConnectionEntry, RuleFrom) -> Unit,
) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    if (list == null || list.rows.isEmpty()) {
        val empty = when {
            list == null -> R.string.connections_empty_stopped
            list.unreadable -> R.string.connections_unreadable
            else -> R.string.connections_empty_running
        }
        Box(Modifier.fillMaxSize().padding(padding).padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(empty), Modifier.testTag(CONNECTIONS_EMPTY), secondary, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        }
        if (list == null) return
    }
    LazyColumn(
        Modifier.fillMaxSize().testTag(CONNECTIONS_LIST),
        contentPadding = PaddingValues(start = 8.dp, top = padding.calculateTopPadding(), end = 8.dp, bottom = padding.calculateBottomPadding() + 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            val status = stringResource(
                R.string.connections_status_live,
                list.rows.count { !it.entry.closed },
                list.rows.count { it.entry.closed },
                stringResource(if (diagnostics) R.string.connections_status_on else R.string.connections_status_off),
            )
            Text(status, Modifier.padding(start = 8.dp, top = 12.dp, end = 8.dp).testTag(CONNECTIONS_STATUS), secondary, style = MaterialTheme.typography.bodyMedium)
        }
        items(list.rows, key = { it.entry.id }) { row ->
            OutlinedCard({ onDetails(row) }, Modifier.animateItem().fillMaxWidth().alpha(if (row.entry.closed) 0.6f else 1f).testTag(CONNECTION_ROW), shape = RoundedCornerShape(16.dp)) {
                Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                        Text(row.title, style = MaterialTheme.typography.titleMedium)
                        Text(row.summary, color = secondary, style = MaterialTheme.typography.bodyMedium)
                    }
                    RuleMenu(row.entry, ruleMenu?.takeIf { it.id == row.entry.id && it.start == row.entry.start }, onRuleMenu, onRule)
                }
            }
        }
    }
}

@Composable
private fun RuleMenu(entry: ConnectionEntry, open: ConnectionEntry?, onRuleMenu: (ConnectionEntry?) -> Unit, onRule: (ConnectionEntry, RuleFrom) -> Unit) {
    Box {
        IconButton({ onRuleMenu(entry) }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more_options)) }
        // Closing, the menu fades with the choices it had; a tap on one of them then does nothing.
        val shown = lastShown(open)
        DropdownMenu(open != null, { onRuleMenu(null) }) {
            if (shown != null) for (rule in RuleFrom.entries) if (rule.offered(shown)) DropdownMenuItem({ Text(stringResource(rule.title)) }, { if (open != null) onRule(open, rule) })
        }
    }
}

/** Test tags of the Connections screen: its list, each row, its status line and the line shown when there is nothing to list. */
const val CONNECTIONS_LIST = "connections_list"
const val CONNECTION_ROW = "connection_row"
const val CONNECTIONS_STATUS = "connections_status"
const val CONNECTIONS_EMPTY = "connections_empty"
