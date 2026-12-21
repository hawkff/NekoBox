package xyz.nekobyte.nekobox.ui

import androidx.annotation.VisibleForTesting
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
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.firewall.FIREWALL_POLICY
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether changes wait for Apply, from plain events: writes, an Apply, and the service's states as any
 * connection hears them. A write marks only while the service runs (a stopped one reads the settings as they are when it
 * starts). An Apply while it runs covers the writes made so far and starts a reload: the service stops and connects
 * again. Until it has, a Connected is the connection it replaces (ignored), its Stopped clears only if nothing was
 * written after the Apply, and the Connected after that Stopped ends the reload; a second Stopped instead is a real stop
 * (the restart was canceled). Outside a reload a Stopped (the user's stop) clears. Not thread-safe; its owner locks.
 */
internal class ApplyPending(private var running: Boolean = false) {
    var pending = false
        private set

    // Writes marked so far.
    private var writes = 0L

    // An Apply's reload under way: the writes it covers, and whether the service has stopped for it yet.
    private class Reload(val covered: Long, var sawStop: Boolean = false)

    private var reload: Reload? = null

    fun written() {
        if (!running) return
        writes++
        pending = true
    }

    /** An Apply is about to drain the writes: what it covers, for [applied]; null with the service already stopped. */
    fun applying(): Long? = if (running) writes.also { reload = Reload(it) } else null

    /** The Apply's reload is sent: done, unless something was written after it drained. */
    fun applied(covered: Long) {
        if (writes == covered) pending = false
    }

    fun service(state: BaseService.State) {
        running = state.canStop
        val reload = reload
        when (state) {
            BaseService.State.Stopped -> if (reload == null || reload.sawStop) {
                pending = false
                this.reload = null
            } else {
                reload.sawStop = true
                if (writes == reload.covered) pending = false
            }

            BaseService.State.Connected -> if (reload?.sawStop == true) this.reload = null

            else -> Unit
        }
    }
}

/**
 * A change the running VPN takes only on a reload, made and not applied yet, for the whole app ([ApplyPending] keeps it):
 * split tunneling (on or off, its mode, its apps) and Global mode as the store takes their writes, anything else when
 * its screen calls [changed]. An Apply or a stop clears it. The service's state is DataStore.serviceState, which every
 * connection to the service writes. Screens offer Apply in a bar from these, never in a message an Undo could share.
 */
object ServiceReload : OnPreferenceDataStoreChangeListener {
    private val unapplied = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = unapplied.asStateFlow()

    private var state = ApplyPending()

    private val keys = setOf(Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL, Key.BLOCKED_APPS, FIREWALL_POLICY, Key.GLOBAL_MODE)
    private val watching = AtomicBoolean()

    // Each event under one lock, the flow following.
    private fun <T> event(change: ApplyPending.() -> T): T = synchronized(this) {
        state.change().also { unapplied.value = state.pending }
    }

    /** Marks the writes of the main process's settings store from now on, and follows the service's states. */
    @OptIn(DelicateCoroutinesApi::class)
    fun watch() {
        DataStore.configurationStore.registerChangeListener(this)
        if (watching.getAndSet(true)) return
        // Unconfined: each state handled in the thread that sets it, before the next, none skipped.
        GlobalScope.launch(Dispatchers.Unconfined) { DataStore.serviceStates.collect { event { service(it) } } }
    }

    override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
        if (key in keys) changed()
    }

    /** A change the running VPN reads only when it reloads was written; from any thread. */
    fun changed() = event { written() }

    /** Forgets everything pending, as a fresh process starts. */
    @VisibleForTesting
    internal fun reset() = synchronized(this) {
        state = ApplyPending(DataStore.serviceState.canStop)
        unapplied.value = false
    }

    /**
     * Waits for a routing profile switch or import under way, drains the settings writes (the store's ordered disk queue,
     * up to the last write marked) and reloads the VPN; what was written meanwhile stays pending.
     */
    suspend fun apply() {
        // A profile writes its settings before its rules: a reload in between would pair the new settings with the old
        // rules. None runs from before the drain until the reload is sent; one after marks its own change.
        RoutingProfiles.withLiveSettled {
            // A service stopped meanwhile reads everything when it starts: nothing to apply.
            val covered = event { applying() } ?: return@withLiveSettled
            DataStore.configurationStore.awaitWrites()
            NekoBox.reloadService()
            event { applied(covered) }
        }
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

/** Whether Apply is to be offered now: changes pending while the VPN runs, as the state goes. */
@Composable
fun rememberApplyOffered(): Boolean {
    val pending by ServiceReload.pending.collectAsState()
    val service by DataStore.serviceStates.collectAsState()
    return pending && service.canStop
}

/**
 * The pending changes and their Apply, as a bar that stays while it is offered
 * ([rememberApplyOffered]): no message takes its place. [onFailed] tells that Apply could not be done; the changes stay
 * pending.
 */
@Composable
fun ApplyReloadBar(modifier: Modifier, onFailed: () -> Unit) {
    Surface(modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 3.dp) {
        Row(Modifier.heightIn(min = 56.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.need_reload), Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            TextButton({ ServiceReload.applyFrom(onFailed) }) { Text(stringResource(R.string.apply)) }
        }
    }
}

/** Test tags of the Apply bar on the screens of their own window, and on the drawer's screens. */
const val APPLY_BAR = "apply_bar"
const val HOME_APPLY_BAR = "home_apply_bar"
