package xyz.nekobyte.nekobox.bg

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ui.MainActivity
import xyz.nekobyte.nekobox.ui.VpnRequestActivity
import android.service.quicksettings.TileService as BaseTileService

/** How the tile shows a state: its icon, its Tile state, and the subtitle under its label (null: the profile's name). */
internal data class TileLook(val icon: Int, val tileState: Int, val subtitle: Int?)

/**
 * Idle is what the binder answers once the service's data is gone, as while it is torn down: it shows as off. The tile
 * runs in the service's process, so a state it did not expect must not throw.
 */
internal fun tileLook(state: BaseService.State, localProtection: Boolean = false) = when (state) {
    BaseService.State.Connecting -> TileLook(R.drawable.ic_service_busy, if (localProtection) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE, R.string.connecting)

    BaseService.State.Connected -> if (localProtection) {
        TileLook(R.drawable.ic_service_idle, Tile.STATE_INACTIVE, R.string.dns_protection_active)
    } else {
        TileLook(R.drawable.ic_service_active, Tile.STATE_ACTIVE, null)
    }

    BaseService.State.Stopping -> TileLook(R.drawable.ic_service_busy, Tile.STATE_UNAVAILABLE, R.string.stopping)

    BaseService.State.Idle, BaseService.State.Stopped -> TileLook(R.drawable.ic_service_idle, Tile.STATE_INACTIVE, R.string.off)
}

// Unlocking or waiting for the binder must not turn a Connect tap into a disconnect, or vice versa.
internal class TileTap(val mode: DnsMode, val state: BaseService.State, val localProtection: Boolean) {
    fun matches(mode: DnsMode, state: BaseService.State, localProtection: Boolean): Boolean {
        if (this.mode != mode || this.localProtection != localProtection) return false
        return this.state == state || (this.state.canStop && state.canStop)
    }
}

// Before binding, the host still knows the last toggle direction. Only profile taps may wait for a binder.
internal fun profileTileTap(tileState: Int?, localProtection: Boolean) = when (tileState) {
    Tile.STATE_ACTIVE -> TileTap(DnsMode.PROFILE, BaseService.State.Connected, false)
    Tile.STATE_INACTIVE -> TileTap(DnsMode.PROFILE, if (localProtection) BaseService.State.Connected else BaseService.State.Stopped, localProtection)
    else -> null
}

class TileService :
    BaseTileService(),
    NekoBoxConnection.Callback {
    private var tapPending: TileTap? = null
    private var shown: TileTap? = null

    private val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_TILE)
    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) = updateTile(state, profileName)

    override fun onServiceConnected(service: INekoBoxService) {
        updateTile(stateOf(service), service.profileName)
        tapPending?.let { tap ->
            tapPending = null
            toggle(tap)
        }
    }

    private fun stateOf(service: INekoBoxService) = BaseService.State.entries.getOrNull(service.state) ?: BaseService.State.Idle

    // Delivered on the main thread: read the title the service set for the new pick instead of
    // querying the profile database here.
    override fun cbSelectorUpdate(id: Long) = updateTile(BaseService.State.Connected, connection.service?.profileName)

    override fun onStartListening() {
        super.onStartListening()
        connection.connect(this, this)
    }

    override fun onStopListening() {
        tapPending = null
        shown = null
        connection.disconnect(this)
        super.onStopListening()
    }

    override fun onClick() {
        val tap = shown ?: profileTileTap(qsTile?.state, DnsSettings.protectingLocally)
        val service = connection.service
        val click = Runnable {
            when {
                tap == null || (service == null && DnsSettings.selectedMode != DnsMode.PROFILE) -> openActivity(MainActivity::class.java)
                tap.mode != DnsSettings.selectedMode -> return@Runnable
                service == null || service === connection.service -> toggle(tap)
            }
        }
        if (isLocked) unlockAndRun(click) else click.run()
    }

    private fun updateTile(serviceState: BaseService.State, profileName: String?) {
        qsTile?.apply {
            val localProtection = DnsSettings.protectingLocally
            val look = tileLook(serviceState, localProtection)
            icon = Icon.createWithResource(this@TileService, look.icon)
            state = look.tileState
            val mode = DnsSettings.selectedMode
            shown = TileTap(mode, serviceState, localProtection)
            val subtitleText = if (mode != DnsMode.PROFILE && serviceState == BaseService.State.Stopped) {
                "${getString(R.string.off)} · ${mode.localTitle()}"
            } else {
                look.subtitle?.let(::getString) ?: profileName
            }
            val resume = localProtection && serviceState.canStop
            if (Build.VERSION.SDK_INT >= 29) {
                label = getString(R.string.app_name)
                subtitle = subtitleText
            } else {
                // Without a subtitle the label names the profile while connected.
                label = if (serviceState.connected || resume || mode != DnsMode.PROFILE) subtitleText ?: getString(R.string.app_name) else getString(R.string.app_name)
            }
            contentDescription = if (resume) {
                val action = "${getString(R.string.app_name)} · ${getString(R.string.connect)}"
                if (Build.VERSION.SDK_INT >= 30) action else "$action · $subtitleText"
            } else {
                label
            }
            if (Build.VERSION.SDK_INT >= 30) {
                stateDescription = if (serviceState.connected && !localProtection) "${getString(R.string.service_connected)} · $subtitleText" else subtitleText
            }
            updateTile()
        }
    }

    private fun toggle(tap: TileTap) {
        val service = connection.service
        if (service == null) {
            if (tap.mode == DnsMode.PROFILE && connection.boundMode != null) tapPending = tap
            return
        }
        val state = stateOf(service)
        if (!tap.matches(DnsSettings.selectedMode, state, service.localProtection) || connection.boundMode != DataStore.serviceMode) return
        if (state.canStop) {
            NekoBox.toggleService(protectingLocally = tap.localProtection)
            return
        }
        if (tap.localProtection || state != BaseService.State.Stopped || !service.stoppedWithoutTunnel()) return
        if (runCatching { DataStore.configurationStore.refreshBlocking() }.isFailure) return
        if (connection.boundMode != DataStore.serviceMode || tap.mode != DnsSettings.mode) return
        when {
            tap.mode != DnsMode.PROFILE -> {
                if (DataStore.serviceMode != Key.MODE_VPN || NetworkAutomation.unattendedStartBlocked() != null) {
                    openActivity(MainActivity::class.java)
                } else {
                    NekoBox.startLocalService(tap.mode)
                }
            }

            needsVpnConsent() -> openActivity(VpnRequestActivity::class.java)

            else -> NekoBox.startService()
        }
    }

    private fun needsVpnConsent() = DataStore.serviceMode == Key.MODE_VPN && VpnService.prepare(this) != null

    // The app's consent screen asks for Android's VPN consent, then connects; a service cannot open it from here.
    @SuppressLint("StartActivityAndCollapseDeprecated") // The Intent form only before Android 14, which has no other.
    private fun openActivity(activity: Class<*>) {
        val intent = Intent(this, activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
