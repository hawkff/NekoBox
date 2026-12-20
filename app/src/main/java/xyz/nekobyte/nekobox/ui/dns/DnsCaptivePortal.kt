package xyz.nekobyte.nekobox.ui.dns

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.SwitchRow

/** Opt-in exception for local modes. The core needs a per-network raw DNS query, available from Android 10. */
@Composable
internal fun DnsCaptivePortalSwitch() {
    if (Build.VERSION.SDK_INT < 29) return
    val enabled by remember { DataStore.configurationStore.flow(DnsSettings.CAPTIVE_PORTAL) { DnsSettings.captivePortal } }
        .collectAsState(DnsSettings.captivePortal)
    var confirming by rememberSaveable { mutableStateOf(false) }
    fun save(value: Boolean) {
        DnsSettings.captivePortal = value
        DnsSettings.changed()
    }
    SwitchRow(
        stringResource(R.string.dns_captive_title),
        stringResource(R.string.dns_captive_summary),
        painterResource(R.drawable.ic_public),
        enabled,
        { if (it) confirming = true else save(false) },
        Modifier.testTag("dns_captive_portal"),
    )
    if (confirming) {
        ConfirmDialog(
            stringResource(R.string.dns_captive_title),
            stringResource(R.string.dns_captive_disclosure),
            stringResource(R.string.dns_captive_allow),
            { confirming = false },
        ) { save(true) }
    }
}
