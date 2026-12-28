package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings

/**
 * Carries out a tap on the connect widget, without a window of its own: the orb connects or disconnects, a chip
 * switches the connection to its profile, or selects it and connects. An activity, so that a start may ask for
 * Android's VPN consent. Only the widget's own intents reach it. A tap on a widget showing another state than the
 * service's only redraws it.
 */
class ConnectWidgetActivity : ComponentActivity() {
    companion object {
        const val EXTRA_PROFILE = "xyz.nekobyte.nekobox.EXTRA_WIDGET_PROFILE"
        const val PROTECTION_SCHEME = "protection"

        // Followed by the name of the BaseService.State the tapped drawing showed.
        const val ACTION_TAP = "xyz.nekobyte.nekobox.WIDGET_TAP."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val chipId = intent.getLongExtra(EXTRA_PROFILE, -1L)
        val drawn = widgetDrawnState(intent.action)
        val drawnProtection = intent.data?.scheme == PROTECTION_SCHEME
        val mode = if (intent.data?.scheme == "dns") DnsMode.entries.singleOrNull { it.name == intent.data?.schemeSpecificPart } else DnsMode.PROFILE
        lifecycleScope.launch {
            val action = withContext(Dispatchers.Default) {
                if (runCatching { DataStore.configurationStore.refreshSuspend() }.isFailure) return@withContext WidgetAction.OPEN_APP
                val tap = currentTap()
                val state = tap.state
                if (mode != DnsSettings.selectedMode || widgetTapStale(drawn, state, drawnProtection, tap.localProtection)) {
                    return@withContext WidgetAction.REDRAW
                }
                if (mode != DnsMode.PROFILE) {
                    return@withContext when {
                        state?.canStop == true -> WidgetAction.TOGGLE
                        state == BaseService.State.Stopped && NetworkAutomation.unattendedStartBlocked() == null -> WidgetAction.START
                        else -> WidgetAction.OPEN_APP
                    }
                }
                widgetProfileAction(chipId, tap, ::currentTap)
            }
            when (action) {
                WidgetAction.TOGGLE -> NekoBox.toggleService(protectingLocally = false)
                WidgetAction.RESUME -> NekoBox.resumeSelectedProfile(chipId)
                WidgetAction.START, WidgetAction.SELECT_AND_START -> if (mode == DnsMode.PROFILE) start() else mode?.let(NekoBox::startLocalService)
                WidgetAction.SWITCH -> NekoBox.reloadService(chipId)
                WidgetAction.OPEN_APP -> startActivity(Intent(this@ConnectWidgetActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                WidgetAction.REDRAW -> ConnectWidgets.refresh(applicationContext).join()
                WidgetAction.SELECT, WidgetAction.NONE -> Unit
            }
            finish()
        }
    }

    private suspend fun currentTap() = tapState(NekoBoxConnection.startedServices()) { ConnectWidgets.ask(applicationContext, it, forRender = false) }

    // Without Android's VPN consent the app's consent screen asks for it, then connects.
    private fun start() {
        if (DataStore.serviceMode == Key.MODE_VPN && VpnService.prepare(this) != null) {
            startActivity(Intent(this, VpnRequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            NekoBox.startService()
        }
    }
}

internal suspend fun widgetProfileAction(chipId: Long, tap: TapState, currentTap: suspend () -> TapState): WidgetAction {
    val selectedId = DataStore.selectedProxy
    val serviceMode = DataStore.serviceMode
    // A chip can outlive its profile. Only a selectable profile in the database may become the selection.
    val chip = chipId.takeIf { it > 0L }?.let { ProfileDatabase.proxyDao.getById(it) }?.takeIf { it.canBuild() && it.isSelectable() }
    val activeId = widgetActiveId(tap, selectedId)
    val action = widgetAction(
        state = tap.state,
        chipId = chipId,
        chipUsable = chip != null,
        activeId = activeId,
        selectedUsable = chipId < 0L && (tap.localProtection || tap.state?.canStop == false) &&
            ProfileDatabase.proxyDao.getById(selectedId)?.let { it.canBuild() && it.isSelectable() } == true,
        autoSelecting = chip != null && chipId != activeId && tap.state?.canStop == true && !tap.localProtection &&
            runningGroupSelectsAutomatically(chip.groupId, tap.runningProfileId.takeIf { it > 0L } ?: DataStore.currentProfile),
        localProtection = tap.localProtection,
    )
    if (chip != null && action in setOf(WidgetAction.RESUME, WidgetAction.SWITCH, WidgetAction.SELECT_AND_START, WidgetAction.SELECT)) {
        // Profile lookups can outlive a handoff between two Connected tunnels, or a more recent pick.
        if (currentTap() != tap || DnsSettings.selectedMode != DnsMode.PROFILE || DataStore.serviceMode != serviceMode || DataStore.selectedProxy != selectedId) {
            return WidgetAction.REDRAW
        }
        DataStore.selectedProxy = chip.id
        DataStore.rememberPick(chip.groupId, chip.id)
        ProfileManager.postUpdate(selectedId, noTraffic = true)
        ProfileManager.postUpdate(chip.id, noTraffic = true)
    }
    return action
}
