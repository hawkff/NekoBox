package xyz.nekobyte.nekobox.ui

import android.content.res.Resources
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import libcore.ProfileCheckResult
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.bg.proto.WireGuardSessionsUnavailable
import xyz.nekobyte.nekobox.bg.proto.checkProfile
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import java.util.Locale

@Composable
internal fun ProfileChecksDialog(profile: ProxyEntity, speed: Boolean, close: () -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var started by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val dismiss = {
        scope.cancel()
        close()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dismiss() }
    NekoDialog(dismiss, stringResource(if (speed) R.string.profile_check_speed else R.string.profile_check_services), {
        DialogButton(stringResource(if (result == null) android.R.string.cancel else android.R.string.ok), onClick = dismiss)
        if (!started) {
            DialogButton(stringResource(if (speed) R.string.profile_check_start else R.string.connection_check_start)) {
                if (started) return@DialogButton
                started = true
                scope.launch {
                    result = try {
                        resources.describeCheck(checkProfile(profile, speed), speed)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val busy = e is LeaseBusyException || (e is WireGuardSessionsUnavailable && e.code == "wireguard_in_use")
                        resources.getString(if (busy) R.string.profile_check_busy else R.string.profile_check_failed)
                    }
                }
            }
        }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Text(profile.displayName(), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val message = when {
                started -> R.string.check_running
                speed -> R.string.profile_check_budget
                else -> R.string.profile_check_targets
            }
            Text(
                result ?: stringResource(message),
                Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

private fun Resources.describeCheck(check: ProfileCheckResult, speed: Boolean): String {
    val unknown = getString(R.string.profile_check_unknown)
    if (speed) {
        fun rate(value: Double) = if (value > 0) getString(R.string.profile_check_mbps, value) else unknown
        return listOf(
            getString(R.string.speed_download, rate(check.downloadMbps)),
            getString(R.string.speed_upload, rate(check.uploadMbps)),
            getString(R.string.profile_check_timing),
        ).joinToString("\n\n")
    }
    val country = check.region.takeIf { it in Locale.getISOCountries() }?.let { Locale.Builder().setRegion(it).build().displayCountry }
    return listOf(
        getString(R.string.profile_check_region, country ?: unknown),
        "Google: " + serviceAnswer(check.google, 204),
        "GitHub: " + serviceAnswer(check.github, 200),
        "OpenAI: " + if (check.regionDenied) getString(R.string.profile_check_region_denied) else serviceAnswer(check.openai, 401),
        getString(R.string.profile_check_scope),
    ).joinToString("\n\n")
}

internal fun Resources.serviceAnswer(status: Int, expected: Int): String {
    val label = when {
        status == 0 -> return getString(R.string.profile_check_unknown)
        status == 401 -> R.string.profile_check_auth
        status == expected -> R.string.profile_check_reachable
        status == 403 || status == 451 -> R.string.profile_check_denied
        status == 429 -> R.string.profile_check_limited
        status == 511 || status in 300..399 || (status == 200 && expected == 204) -> R.string.profile_check_portal
        else -> R.string.profile_check_other
    }
    return getString(label, status)
}
