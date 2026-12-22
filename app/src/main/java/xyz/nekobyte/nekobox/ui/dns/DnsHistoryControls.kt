package xyz.nekobyte.nekobox.ui.dns

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsHistory
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.HorizonCard
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow

/** The DNS activity as the service last reported it, read every two seconds while the screen shows. */
@Stable
internal class DnsActivity {
    var snapshot by mutableStateOf<DnsHistory.Snapshot?>(null)
        internal set
    var failed by mutableStateOf(false)
        internal set
    var inspect by mutableStateOf<HistoryRequest?>(null)

    /** The open history, over the screen that holds this. */
    @Composable
    fun Screen() {
        // The totals are here at once; until the names are read too, the history shows that it is loading.
        inspect?.let { request -> DnsHistoryScreen(snapshot?.takeIf { it.epochId != null || it.hours == null }, request) { inspect = null } }
    }
}

@Composable
internal fun rememberDnsActivity(paused: Boolean = false): DnsActivity {
    val owner = LocalLifecycleOwner.current
    val activity = remember { DnsActivity() }
    val inspecting = activity.inspect != null
    LaunchedEffect(owner, paused, inspecting) {
        if (paused) return@LaunchedEffect
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var nextPrune = 0L
            while (isActive) {
                try {
                    val now = SystemClock.elapsedRealtime()
                    // Closing the history reads again without names, which drops the ones in memory.
                    activity.snapshot = DnsHistory.snapshot(inspecting, now >= nextPrune, activity.snapshot)
                    if (now >= nextPrune && activity.snapshot?.counts?.unavailable != true) nextPrune = now + 60_000
                    activity.failed = false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    activity.snapshot = null
                    activity.inspect = null
                    activity.failed = true
                }
                delay(2000)
            }
        }
    }
    // Names stay in memory only while the screen shows.
    LifecycleStartEffect(activity) { onStopOrDispose { activity.snapshot = null } }
    return activity
}

/** What the filter swallowed this session; a tap opens the blocked queries. */
@Composable
internal fun DnsActivityCard(activity: DnsActivity, title: String, summary: String, enabled: Boolean = true) {
    val counts = activity.snapshot?.counts
    HorizonCard(
        title,
        summary,
        counts?.let { it.blocked / it.total.coerceAtLeast(1).toFloat() },
        { activity.inspect = HistoryRequest(HistoryFilter.BLOCKED) },
        enabled = enabled,
    )
}

@Composable
internal fun DnsHistoryControls(highlighted: Boolean) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var writeError by remember { mutableStateOf(false) }
    var retention by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    val activity = rememberDnsActivity(busy)
    val readError = activity.failed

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

    val state = activity.snapshot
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
            DnsActivityCard(activity, stringResource(R.string.dns_history_counts, counts.blocked, counts.total), summary, enabled = !busy)
        }
        counts?.failure?.takeIf { it.recent(System.currentTimeMillis()) }?.let { failure ->
            SettingRow(
                stringResource(R.string.dns_history_error),
                failure.locationLabel(),
                painterResource(R.drawable.ic_warning),
                { activity.inspect = HistoryRequest(HistoryFilter.ERRORS, failure) },
                enabled = !busy,
                onClickLabel = stringResource(R.string.group_show_details),
            ) { Icon(painterResource(R.drawable.ic_manage_search), null, tint = MaterialTheme.colorScheme.error) }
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
                { activity.inspect = HistoryRequest(HistoryFilter.ALL) },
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
    activity.Screen()
}

@Composable
private fun retentionLabel(hours: Int) = stringResource(
    when (hours) {
        1 -> R.string.dns_history_hour
        6 -> R.string.dns_history_six_hours
        else -> R.string.dns_history_day
    },
)
