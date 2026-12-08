package xyz.nekobyte.nekobox.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.PreferenceDataStore
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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

/**
 * Split tunneling (on or off, its mode, its apps) changed while the VPN runs and is not applied yet, for the whole app.
 * Only a write marks it, as the store takes the write; only a finished Apply or a stopped service clears it. Screens
 * offer Apply from it ([offerSplitTunnelingReload]) and never change it.
 */
object SplitTunnelingReload : OnPreferenceDataStoreChangeListener {
    private val unapplied = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = unapplied.asStateFlow()

    /** The VPN's state as the app's screens last heard it from the service. */
    val service = MutableStateFlow(BaseService.State.Idle)

    // Writes marked so far, so an Apply clears only what it drained.
    private var writes = 0L

    private val keys = setOf(Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL)

    /** Marks the writes of the main process's settings store from now on. */
    fun watch() = DataStore.configurationStore.registerChangeListener(this)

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
}

/**
 * While this screen is resumed and the VPN runs, offers Apply for pending split tunneling changes, and takes the offer
 * away once they are applied: on each change of either, after recreation and on each return to the screen.
 */
fun ThemedActivity.offerSplitTunnelingReload() {
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var offer: Snackbar? = null
            try {
                combine(SplitTunnelingReload.pending, SplitTunnelingReload.service) { pending, state -> pending && state.canStop }
                    .distinctUntilChanged()
                    .collect { show ->
                        offer?.dismiss()
                        offer = if (show) applyOffer().apply { show() } else null
                    }
            } finally {
                offer?.dismiss()
            }
        }
    }
}

private fun ThemedActivity.applyOffer() = snackbar(getString(R.string.need_reload)).setDuration(Snackbar.LENGTH_INDEFINITE).setAction(R.string.apply) {
    runOnDefaultDispatcher {
        try {
            SplitTunnelingReload.apply()
        } catch (e: Exception) {
            Logs.w(e)
            // The coroutine can outlive the activity; the change stays pending and is offered again on return.
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) snackbar(getString(R.string.service_failed)).show()
            }
        }
    }
}
