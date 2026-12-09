package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.preference.PreferenceDataStore
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Split tunneling (on or off, its mode, its apps) changed while the VPN runs and is not applied yet, for the whole app.
 * Only a write marks it, as the store takes the write; only a finished Apply or a stopped service clears it. The service's
 * state is DataStore.serviceState, as any connection hears it. Screens offer Apply from these and never change them.
 */
object SplitTunnelingReload : OnPreferenceDataStoreChangeListener {
    private val unapplied = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = unapplied.asStateFlow()

    // Writes marked so far, so an Apply clears only what it drained.
    private var writes = 0L

    // The writes an Apply's reload covers, until the service is connected again: a stop on the way (the reload's own)
    // clears only those, not a write the restarted service may not have read.
    private var reloading: Long? = null

    private val keys = setOf(Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL)
    private val watching = AtomicBoolean()

    /** Marks the writes of the main process's settings store from now on, and clears what a stopped service leaves. */
    @OptIn(DelicateCoroutinesApi::class)
    fun watch() {
        DataStore.configurationStore.registerChangeListener(this)
        if (watching.getAndSet(true)) return
        // Unconfined: cleared in the thread that hears the stop, before anything reads it.
        GlobalScope.launch(Dispatchers.Unconfined) {
            DataStore.serviceStates.collect {
                when (it) {
                    BaseService.State.Stopped -> stopped()
                    BaseService.State.Connected -> synchronized(this@SplitTunnelingReload) { reloading = null }
                    else -> Unit
                }
            }
        }
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key !in keys) return
        synchronized(this) {
            // A stopped VPN reads the settings as they are when it starts.
            if (!DataStore.serviceState.canStop) return
            writes++
            unapplied.value = true
        }
    }

    /** The VPN stopped: its next start reads the settings as they are, all of them but those after an Apply's drain. */
    fun stopped() = synchronized(this) {
        if (writes <= (reloading ?: writes)) unapplied.value = false
        reloading = null
    }

    /**
     * Drains the settings writes (the store's ordered disk queue, up to the last write marked) and reloads the VPN; what
     * was written meanwhile stays pending.
     */
    suspend fun apply() {
        val drained = synchronized(this) { writes.also { reloading = it } }
        DataStore.configurationStore.awaitWrites()
        NekoBox.reloadService()
        synchronized(this) { if (writes == drained) unapplied.value = false }
    }

    /** Apply from a screen: [failed] runs on the main thread when it could not be done; the change stays pending. */
    fun applyFrom(failed: () -> Unit) = runOnDefaultDispatcher {
        try {
            apply()
        } catch (e: Exception) {
            Logs.w(e)
            onMainDispatcher { failed() }
        }
    }
}

/** Whether Apply is to be offered now: split tunneling changes pending while the VPN runs, as the state goes. */
@Composable
fun rememberApplyOffered(): Boolean {
    val pending by SplitTunnelingReload.pending.collectAsState()
    val service by DataStore.serviceStates.collectAsState()
    return pending && service.canStop
}

/**
 * The pending split tunneling changes and their Apply, as a bar that stays while it is offered ([rememberApplyOffered]):
 * no message takes its place. [onFailed] tells that Apply could not be done; the changes stay pending.
 */
@Composable
fun ApplyReloadBar(modifier: Modifier, onFailed: () -> Unit) {
    Surface(modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 3.dp) {
        Row(Modifier.heightIn(min = 56.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.need_reload), Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            TextButton({ SplitTunnelingReload.applyFrom(onFailed) }) { Text(stringResource(R.string.apply)) }
        }
    }
}

/** Test tags of the Apply bar on Split tunneling and on the drawer's screens. */
const val APPLY_BAR = "apply_bar"
const val HOME_APPLY_BAR = "home_apply_bar"
