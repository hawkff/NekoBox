package xyz.nekobyte.nekobox.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.PreferenceDataStore
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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

    private val keys = setOf(Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL)
    private val watching = AtomicBoolean()

    /** Whether Apply is to be offered now: changes pending while the VPN runs. */
    val offered get() = pending.value && DataStore.serviceState.canStop

    /** Marks the writes of the main process's settings store from now on, and clears what a stopped service leaves. */
    @OptIn(DelicateCoroutinesApi::class)
    fun watch() {
        DataStore.configurationStore.registerChangeListener(this)
        if (watching.getAndSet(true)) return
        // Unconfined: cleared in the thread that hears the stop, before anything reads it.
        GlobalScope.launch(Dispatchers.Unconfined) {
            DataStore.serviceStates.collect { if (it == BaseService.State.Stopped) stopped() }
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

    /** The VPN stopped: its next start reads the settings as they are. */
    fun stopped() = synchronized(this) { unapplied.value = false }

    /** Drains the settings writes and reloads the VPN; what was written meanwhile stays pending. */
    suspend fun apply() {
        val drained = synchronized(this) { writes }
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

/**
 * Home's Apply for pending split tunneling changes: a snackbar shown while [SplitTunnelingReload.offered] holds and Home
 * is resumed. Every event that may change that shows it again or takes it away: the state, a return to Home, and any of
 * Home's snackbars going, this one too unless by its own Apply ([dismissed]).
 */
class HomeReloadOffer(private val home: ThemedActivity) {
    private var offer: Snackbar? = null

    fun start() {
        home.lifecycleScope.launch {
            home.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                try {
                    combine(SplitTunnelingReload.pending, DataStore.serviceStates) { _, _ -> }.collect { update() }
                } finally {
                    offer?.dismiss()
                    offer = null
                }
            }
        }
    }

    /** A snackbar of Home went: the offer comes back unless it went by Apply or by [update] taking it away. */
    fun dismissed(snackbar: Snackbar?, event: Int) {
        if (snackbar === offer) {
            offer = null
            // Replaced by another message: offered again when that one goes.
            if (event == Snackbar.Callback.DISMISS_EVENT_ACTION || event == Snackbar.Callback.DISMISS_EVENT_MANUAL || event == Snackbar.Callback.DISMISS_EVENT_CONSECUTIVE) return
        }
        update()
    }

    private fun update() {
        val wanted = SplitTunnelingReload.offered && home.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if (!wanted) {
            offer?.dismiss()
            offer = null
            return
        }
        if (offer?.isShownOrQueued == true) return
        offer = home.snackbar(home.getString(R.string.need_reload)).setDuration(Snackbar.LENGTH_INDEFINITE).setAction(R.string.apply) {
            SplitTunnelingReload.applyFrom { if (!home.isFinishing && !home.isDestroyed) home.snackbar(home.getString(R.string.service_failed)).show() }
        }.apply { show() }
    }
}
