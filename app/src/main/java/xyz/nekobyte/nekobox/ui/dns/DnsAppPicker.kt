package xyz.nekobyte.nekobox.ui.dns

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsRulePair
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.ListedApp
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.loadListedApps
import xyz.nekobyte.nekobox.ui.filterApps
import xyz.nekobyte.nekobox.utils.PackageCache

/** Pick one owner for a preview, or open its rules. Removed apps stay editable but cannot be previewed. */
@Composable
internal fun DnsAppPicker(
    saved: Map<String, DnsRulePair>,
    dismiss: () -> Unit,
    preview: Boolean = false,
    choose: (String?) -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<ListedApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        apps = try {
            loadListedApps(context.packageManager, appsOnly = true)
                .filter { it.uid % 100_000 in 10_000..19_999 && PackageCache.isPackageName(it.packageName) }
                .sortedWith(compareByDescending<ListedApp> { it.packageName in saved }.thenBy { it.name.lowercase() })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
            emptyList()
        }
    }
    NekoDialog(dismiss, stringResource(if (preview) R.string.dns_check_app else R.string.dns_app_rules), {
        DialogButton(stringResource(android.R.string.cancel), onClick = dismiss)
    }) {
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("dns_app_search"),
            singleLine = true,
            label = { Text(stringResource(R.string.search_apps)) },
        )
        val loaded = apps
        if (loaded == null) {
            CircularProgressIndicator(Modifier.padding(24.dp))
        } else {
            val absent = remember(loaded, saved) { if (preview) emptySet() else saved.keys - loaded.map { it.packageName }.toSet() }
            val missing = absent.filter { it.contains(query.trim(), ignoreCase = true) }
            val matches = remember(loaded, query) { filterApps(loaded, query.trim(), includeSystem = true) }
            LazyColumn(Modifier.fillMaxWidth()) {
                if (!preview) item { Text(stringResource(R.string.dns_app_uid_hint), Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) }
                if (preview && query.isBlank()) item { SettingRow(stringResource(R.string.dns_global), null, null, { choose(null) }) }
                if (failed) item { Text(stringResource(R.string.app_list_permission_denied), Modifier.padding(24.dp)) }
                items(missing, key = { it }) { pkg ->
                    SettingRow(pkg, stringResource(R.string.dns_app_unavailable), null, { choose(pkg) })
                }
                items(matches, key = { it.packageName }) { app ->
                    val pair = saved[app.packageName]
                    val summary = if (pair == null) {
                        app.packageName
                    } else {
                        val count = stringResource(R.string.dns_filter_rule_counts, pair.allow.entryCount(), pair.deny.entryCount())
                        "${app.packageName}\n$count"
                    }
                    SettingRow(app.name, summary, null, { choose(app.packageName) })
                }
                if (matches.isEmpty() && missing.isEmpty() && !failed) {
                    item { Text(if (query.isBlank()) stringResource(R.string.app_list_empty) else stringResource(R.string.app_list_no_match, query), Modifier.padding(24.dp)) }
                }
            }
        }
    }
}
