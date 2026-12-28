package xyz.nekobyte.nekobox.ui.dns

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.dns.DnsSources
import xyz.nekobyte.nekobox.ui.AppPickerActivity
import xyz.nekobyte.nekobox.ui.MainActivity
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity
import xyz.nekobyte.nekobox.ui.profile.TextMateSetup

@Composable
private fun <T> stored(key: String, read: () -> T): T = remember(key) { DataStore.configurationStore.flow(key, read) }.collectAsState(remember(key) { read() }).value

private enum class Panel { LISTS, APPS, CHECK }

@Composable
internal fun DnsFilterControls(highlighted: Boolean) {
    val context = LocalContext.current
    val vpn = stored(Key.SERVICE_MODE) { DataStore.serviceMode } == Key.MODE_VPN
    val mode by DnsSettings.modes.collectAsState(DnsSettings.mode)
    val local = mode != DnsMode.PROFILE
    val enabled = stored(DnsSettings.ENABLED) { DnsSettings.enabled }
    val builtin = stored(DnsSettings.BUILTIN) { DnsSettings.builtin }
    val sources = stored(DnsSettings.SOURCES) {
        try {
            DnsSources.policySources()
        } catch (_: Exception) {
            null
        }
    }
    val allow = stored(DnsSettings.ALLOW) { DnsSettings.allow }
    val deny = stored(DnsSettings.DENY) { DnsSettings.deny }
    val apps = stored(DnsSettings.APPS) { DnsSettings.apps }
    val policies = stored(DnsSettings.APP_RULES) { runCatching { DnsSettings.appRules() }.getOrNull() }
    val main = LocalActivity.current as? MainActivity
    val state by DataStore.serviceStates.collectAsState()
    var degraded by remember { mutableStateOf(false) }
    LaunchedEffect(main, state) {
        degraded = state.connected && withContext(Dispatchers.IO) {
            runCatching { main?.connection?.service?.dnsListDegraded == true }.getOrDefault(false)
        }
    }
    val cname = stored(DnsSettings.CNAME) { DnsSettings.cname }
    val fakeDns = stored(Key.ENABLE_FAKEDNS) { DataStore.enableFakeDns }
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val selected = result.data?.getStringExtra(AppPickerActivity.EXTRA_PACKAGES)
        if (result.resultCode == Activity.RESULT_OK && selected != null && selected != DnsSettings.apps) {
            DnsSettings.apps = selected
            DnsSettings.changed()
        }
    }
    val selectedLists = sources?.count { it.enabled }
    // The rules open in the code editor.
    LaunchedEffect(Unit) { TextMateSetup.preload(context) }
    Column {
        SectionHeader(stringResource(R.string.dns_filter_section))
        SwitchRow(
            stringResource(R.string.dns_filter_title),
            stringResource(
                when {
                    !vpn -> R.string.dns_filter_vpn_required
                    local -> R.string.dns_filter_always_on
                    else -> R.string.dns_filter_profile
                },
            ),
            painterResource(R.drawable.ic_security),
            local || enabled,
            {
                DnsSettings.enabled = it
                DnsSettings.changed()
            },
            enabled = !local && (vpn || enabled),
            highlighted = highlighted,
            showSwitch = !local,
        )
        EditorNote(stringResource(R.string.dns_filter_deferred), Modifier.padding(start = 56.dp, end = 16.dp))
        if (degraded) {
            Text(
                stringResource(R.string.dns_list_degraded),
                Modifier.padding(start = 56.dp, end = 16.dp, top = 8.dp),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!builtin && selectedLists == 0 && deny.isBlank() && policies?.values?.none { it.deny.isNotBlank() } == true) {
            Text(
                stringResource(R.string.dns_filter_empty),
                Modifier.padding(start = 56.dp, end = 16.dp, top = 8.dp),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        SwitchRow(
            stringResource(R.string.dns_filter_builtin),
            stringResource(R.string.dns_filter_offline),
            null,
            builtin,
            {
                DnsSettings.builtin = it
                DnsSettings.changed()
            },
        )
        SettingRow(
            stringResource(R.string.dns_filter_lists),
            if (selectedLists == null) {
                stringResource(R.string.dns_filter_read_failure)
            } else {
                stringResource(R.string.dns_filter_lists_summary, selectedLists)
            },
            painterResource(R.drawable.ic_lists),
            { panel = Panel.LISTS },
            enabled = sources != null,
        )
        SettingRow(
            stringResource(R.string.dns_filter_rules),
            stringResource(R.string.dns_filter_rule_counts, allow.entryCount(), deny.entryCount()),
            painterResource(R.drawable.ic_domain),
            { context.startActivity(ConfigEditActivity.dnsRulesIntent(context)) },
            Modifier.testTag("dns_personal_rules"),
        )
        SettingRow(
            stringResource(R.string.dns_app_rules),
            if (policies == null) stringResource(R.string.dns_filter_read_failure) else stringResource(R.string.dns_app_rules_hint, policies.size),
            painterResource(R.drawable.ic_apps),
            { panel = Panel.APPS },
            Modifier.testTag("dns_app_rules"),
            enabled = policies != null,
        )
        SettingRow(
            stringResource(R.string.dns_filter_apps, apps.entryCount()),
            stringResource(R.string.dns_filter_apps_hint),
            painterResource(R.drawable.ic_apps),
            { picker.launch(AppPickerActivity.intent(context, apps, appsOnly = true)) },
        )
        SwitchRow(
            stringResource(R.string.dns_filter_cname),
            stringResource(if (!local && fakeDns) R.string.dns_filter_fakeip else R.string.dns_filter_cname_hint),
            painterResource(R.drawable.ic_alt_route),
            cname,
            {
                DnsSettings.cname = it
                DnsSettings.changed()
            },
        )
        SettingRow(
            stringResource(R.string.dns_filter_check),
            stringResource(R.string.dns_filter_check_hint),
            painterResource(R.drawable.ic_manage_search),
            { panel = Panel.CHECK },
            enabled = vpn && (local || enabled),
        )
        DnsCoverageControls()
    }
    when (panel) {
        Panel.LISTS -> if (sources != null) DnsFilterLists(sources) { panel = null }

        Panel.APPS -> if (policies != null) {
            DnsAppPicker(policies, { panel = null }) { pkg ->
                panel = null
                if (pkg != null) context.startActivity(ConfigEditActivity.dnsRulesIntent(context, pkg))
            }
        }

        Panel.CHECK -> DnsFilterCheck(sources.orEmpty()) { panel = null }

        null -> Unit
    }
}

internal fun String.entryCount() = lineSequence().count { it.isNotBlank() }
