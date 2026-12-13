package xyz.nekobyte.nekobox.ui.dns

import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.SiteEchOutcome
import xyz.nekobyte.nekobox.dns.checkSiteEch
import xyz.nekobyte.nekobox.ui.MainActivity
import xyz.nekobyte.nekobox.ui.ServiceReload
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.SettingRow

@Composable
internal fun SiteEchCheck(highlighted: Boolean) {
    var open by remember { mutableStateOf(false) }
    val supported = Build.VERSION.SDK_INT >= 29
    SettingRow(
        stringResource(R.string.site_ech_title),
        stringResource(if (supported) R.string.site_ech_summary else R.string.dns_coverage_old),
        painterResource(R.drawable.ic_public),
        { open = true },
        Modifier.testTag("site_ech"),
        enabled = supported,
        highlighted = highlighted,
    )
    if (open) SiteEchDialog { open = false }
}

@Composable
private fun SiteEchDialog(close: () -> Unit) {
    val main = LocalActivity.current as? MainActivity
    val state by DataStore.serviceStates.collectAsState()
    val pending by ServiceReload.pending.collectAsState()
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<SiteEchOutcome?>(null) }
    LifecycleResumeEffect(state, pending) {
        onPauseOrDispose {
            job?.cancel()
            job = null
            result = null
        }
    }
    val unavailable = when {
        !state.connected || main?.connection?.boundMode != Key.MODE_VPN -> R.string.site_ech_connect
        pending -> R.string.site_ech_pending
        else -> null
    }
    NekoDialog(close, stringResource(R.string.site_ech_title), {
        val focus = LocalFocusManager.current
        DialogButton(stringResource(R.string.close), onClick = close)
        DialogButton(stringResource(R.string.connection_check_start), unavailable == null && job == null && host.isNotBlank()) {
            focus.clearFocus()
            result = null
            val service = main?.connection?.takeIf { it.boundMode == Key.MODE_VPN }?.service
            job = scope.launch {
                result = checkSiteEch(host, service)
                job = null
            }
        }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Text(stringResource(R.string.site_ech_lookup), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                host,
                {
                    if (it.length <= 1024) {
                        host = it
                        result = null
                    }
                },
                Modifier.fillMaxWidth().padding(top = 12.dp).testTag("site_ech_host"),
                label = { Text(stringResource(R.string.site_ech_host)) },
                singleLine = true,
                readOnly = job != null,
                isError = result?.message == R.string.site_ech_invalid,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
            )
            val outcome = result
            val status = when {
                unavailable != null -> stringResource(unavailable)
                job != null -> stringResource(R.string.check_running)
                outcome?.ttl != null -> stringResource(outcome.message, outcome.ttl)
                outcome != null -> stringResource(outcome.message)
                else -> null
            }
            if (status != null) {
                Text(status, Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleMedium)
            }
            Text(
                stringResource(R.string.site_ech_limits),
                Modifier.padding(top = 12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
