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
                val tap = tapState(NekoBoxConnection.startedServices()) { ConnectWidgets.ask(applicationContext, it) }
                val state = tap.state
                if (mode != DnsSettings.selectedMode || widgetTapStale(drawn, state, drawnProtection, tap.localProtection)) {
                    ConnectWidgets.refresh(applicationContext).join()
                    return@withContext WidgetAction.REDRAW
                }
                if (mode != DnsMode.PROFILE) {
                    return@withContext when {
                        state?.canStop == true -> WidgetAction.TOGGLE
                        state == BaseService.State.Stopped && NetworkAutomation.unattendedStartBlocked() == null -> WidgetAction.START
                        else -> WidgetAction.OPEN_APP
                    }
                }
                // The id comes from an intent: it acts only once it names a profile in the database this version can
                // connect with as the selected profile. A chip drawn before its profile was archived or deleted opens the
                // app instead.
                val chip = chipId.takeIf { it > 0L }?.let { ProfileDatabase.proxyDao.getById(it) }?.takeIf { it.canBuild() && it.isSelectable() }
                val selectedId = DataStore.selectedProxy
                val activeId = widgetActiveId(tap, selectedId)
                val action = widgetAction(
                    state = state,
                    chipId = chipId,
                    chipUsable = chip != null,
                    // Running, the chip of the profile the service runs has nothing to switch to, also when its group
                    // picked it; this process's selection can be older.
                    activeId = activeId,
                    selectedUsable = ProfileDatabase.proxyDao.getById(selectedId)?.let { it.canBuild() && it.isSelectable() } == true,
                    autoSelecting = chip != null && state?.canStop == true && !tap.localProtection &&
                        runningGroupSelectsAutomatically(chip.groupId, tap.runningProfileId.takeIf { it > 0L } ?: DataStore.currentProfile),
                    localProtection = tap.localProtection,
                )
                if (chip != null && action in setOf(WidgetAction.RESUME, WidgetAction.SWITCH, WidgetAction.SELECT_AND_START, WidgetAction.SELECT)) {
                    // As a pick in the app's lists: it leads its list's Recent, and the lists show the new selection.
                    val previous = DataStore.selectedProxy
                    DataStore.selectedProxy = chip.id
                    DataStore.rememberPick(chip.groupId, chip.id)
                    ProfileManager.postUpdate(previous, noTraffic = true)
                    ProfileManager.postUpdate(chip.id, noTraffic = true)
                }
                action
            }
            when (action) {
                WidgetAction.TOGGLE -> NekoBox.toggleService(protectingLocally = false)
                WidgetAction.RESUME -> NekoBox.resumeSelectedProfile()
                WidgetAction.START, WidgetAction.SELECT_AND_START -> if (mode == DnsMode.PROFILE) start() else mode?.let(NekoBox::startLocalService)
                WidgetAction.SWITCH -> NekoBox.reloadService(chipId)
                WidgetAction.OPEN_APP -> startActivity(Intent(this@ConnectWidgetActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                WidgetAction.SELECT, WidgetAction.REDRAW, WidgetAction.NONE -> Unit
            }
            finish()
        }
    }

    // Without Android's VPN consent the app's consent screen asks for it, then connects.
    private fun start() {
        if (DataStore.serviceMode == Key.MODE_VPN && VpnService.prepare(this) != null) {
            startActivity(Intent(this, VpnRequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            NekoBox.startService()
        }
    }
}
