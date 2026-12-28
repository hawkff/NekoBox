package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.os.Bundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.delay
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.dnsPresets
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.dns.DnsCaptivePortalSwitch
import xyz.nekobyte.nekobox.ui.dns.DnsFilterControls
import xyz.nekobyte.nekobox.ui.dns.DnsHistoryControls
import xyz.nekobyte.nekobox.ui.dns.DnsModeControls
import xyz.nekobyte.nekobox.ui.dns.DnsResolverEchControls
import xyz.nekobyte.nekobox.ui.dns.DnsResolverPicker
import xyz.nekobyte.nekobox.ui.dns.DnsResolverRow
import xyz.nekobyte.nekobox.ui.dns.DnsSecondaryResolver
import xyz.nekobyte.nekobox.ui.dns.SiteEchCheck

internal const val DNS_PAGE = "screen_dns"
internal const val RESOLVER_ECH = "resolverEch"
internal const val SITE_ECH = "siteEch"

class DnsFragment : ComposeToolbarFragment() {
    override val title = R.string.cag_dns
    private val behavior = SettingsBehavior(this)
    internal var highlight by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        highlight = savedInstanceState?.getString(HIGHLIGHT)
        savedInstanceState?.getString(EDITING)?.let(behavior::reopen)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(EDITING, behavior.editing)
        outState.putString(HIGHLIGHT, highlight)
    }

    @Composable
    override fun Screen(bottomRoom: Dp) {
        val shell = activity as? MainActivity
        val fromSettings = shell?.backStack?.getOrNull(1) == Destination.Settings && shell.backStack.last() == Destination.Dns
        NekoScaffold(stringResource(title), ::openDrawer, bottomRoom, onUp = if (fromSettings) ({ shell.pop() }) else null) { padding ->
            behavior.DnsPage(padding, highlight) { highlight = null }
            behavior.Dialog()
        }
    }

    private companion object {
        const val EDITING = "editing"
        const val HIGHLIGHT = "highlight"
    }
}

/** The same targets for Settings search and the screen. Only the original profile settings belong to the XML API schema. */
internal fun dnsPageRows(context: Context): List<SettingItem> {
    fun section(key: String, title: Int, summary: Int) = SettingItem(SettingKind.ACTION, key, context.getString(title), context.getString(summary), 0, null)
    val (resolvers, advanced) = readSettingsSchema(context, R.xml.settings_dns).partition { it.key == Key.REMOTE_DNS || it.key == Key.DIRECT_DNS }
    return listOf(
        section(DnsSettings.MODE, R.string.dns_screen_mode, R.string.dns_screen_mode_options),
        section(DnsSettings.ENDPOINT, R.string.dns_screen_standalone, R.string.dns_screen_standalone_hint),
    ) + resolvers + listOf(
        section(RESOLVER_ECH, R.string.dns_ech_title, R.string.dns_ech_hint),
        section(SITE_ECH, R.string.site_ech_title, R.string.site_ech_summary),
        section(DnsSettings.ENABLED, R.string.dns_screen_filter, R.string.dns_screen_filter_options),
        section(DnsSettings.HISTORY, R.string.dns_screen_history, R.string.dns_screen_history_options),
    ) + advanced
}

@Composable
private fun SettingsBehavior.DnsPage(padding: PaddingValues, highlight: String?, onHighlighted: () -> Unit) {
    val context = LocalContext.current
    val rows = remember(context) { dnsPageRows(context) }
    val presets = remember(context) { dnsPresets(context) }
    val list = rememberLazyListState()
    // Asynchronous history counts can push a search target below the viewport.
    var historyHeight by remember { mutableIntStateOf(0) }
    var picker by rememberSaveable { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxSize().testTag(SETTINGS_LIST), list, padding) {
        items(rows, key = { it.key ?: it.title }) { row ->
            when (row.key) {
                DnsSettings.MODE -> Column(Modifier.testTag("dns_screen_mode")) {
                    DnsModeControls(highlight == row.key) { dismiss ->
                        DnsResolverPicker(rows.first { it.key == DnsSettings.ENDPOINT }, presets, onDismiss = dismiss)
                    }
                }

                DnsSettings.ENABLED -> Column(Modifier.testTag("dns_screen_filter")) { DnsFilterControls(highlight == row.key) }

                DnsSettings.HISTORY -> Column(Modifier.testTag("dns_screen_history").onSizeChanged { historyHeight = it.height }) { DnsHistoryControls(highlight == row.key) }

                DnsSettings.ENDPOINT, Key.REMOTE_DNS, Key.DIRECT_DNS -> {
                    if (row.key == DnsSettings.ENDPOINT) SectionHeader(stringResource(R.string.dns_screen_resolvers))
                    DnsResolverRow(row, presets, highlight == row.key) { picker = row.key }
                    if (row.key == DnsSettings.ENDPOINT) {
                        DnsSecondaryResolver(presets)
                        DnsCaptivePortalSwitch()
                    }
                }

                RESOLVER_ECH -> DnsResolverEchControls(highlight == row.key)

                SITE_ECH -> SiteEchCheck(highlight == row.key)

                else -> Row(row, highlighted = highlight != null && highlight == row.key)
            }
        }
    }
    LaunchedEffect(highlight, historyHeight) {
        if (highlight == null) return@LaunchedEffect
        val index = rows.indexOfFirst { it.key == highlight }
        if (index >= 0) list.scrollToItem(index)
        delay(1000)
        onHighlighted()
    }
    if (picker != null) {
        rows.firstOrNull { it.key == picker }?.let { row ->
            DnsResolverPicker(row, presets, onDismiss = { picker = null }) { change(row, it) }
        }
    }
}
