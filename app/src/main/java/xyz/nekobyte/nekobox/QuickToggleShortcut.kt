/*
 *                                                                             *
 *  Copyright (C) 2017 by Max Lv <max.c.lv@gmail.com>                          *
 *  Copyright (C) 2017 by Mygod Studio <contact-shadowsocks-android@mygod.be>  *
 *                                                                             *
 *  This program is free software: you can redistribute it and/or modify       *
 *  it under the terms of the GNU General Public License as published by       *
 *  the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                        *
 *                                                                             *
 *  This program is distributed in the hope that it will be useful,            *
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 *  GNU General Public License for more details.                               *
 *                                                                             *
 *  You should have received a copy of the GNU General Public License          *
 *  along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                             *
 *******************************************************************************/

package xyz.nekobyte.nekobox

import android.app.Activity
import android.content.Intent
import android.content.pm.ShortcutManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.getSystemService
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NamedProfile
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.namedProfile
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.ui.confirmVpnShortcut

@Suppress("DEPRECATION")
class QuickToggleShortcut :
    Activity(),
    NekoBoxConnection.Callback {
    private val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_SHORTCUT)
    private var profileId = -1L
    private var confirmation: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_CREATE_SHORTCUT) {
            setResult(
                RESULT_OK,
                ShortcutManagerCompat.createShortcutResultIntent(
                    this,
                    ShortcutInfoCompat.Builder(this, "toggle")
                        .setIntent(
                            Intent(
                                this,
                                QuickToggleShortcut::class.java,
                            ).setAction(Intent.ACTION_MAIN),
                        )
                        .setIcon(
                            IconCompat.createWithResource(
                                this,
                                R.drawable.ic_qu_shadowsocks_launcher,
                            ),
                        )
                        .setShortLabel(getString(R.string.quick_toggle))
                        .build(),
                ),
            )
            finish()
        } else {
            profileId = intent.getLongExtra("profile", -1L)
            confirmation = confirmVpnShortcut(R.string.quick_toggle, R.string.shortcut_toggle_confirmation) {
                connection.connect(this, this)
            }
            if (Build.VERSION.SDK_INT >= 25) {
                getSystemService<ShortcutManager>()!!.reportShortcutUsed(
                    if (profileId >= 0) "shortcut-profile-$profileId" else "toggle",
                )
            }
        }
    }

    override fun onServiceConnected(service: INekoBoxService) {
        val state = BaseService.State.values()[service.state]
        // The "profile" extra comes from an untrusted launching intent (these shortcut
        // activities are reachable by the launcher and by other apps). Validate it against the
        // DB off the main thread, then apply the service action on the main thread. Only honor
        // a profile id that resolves to a real profile; otherwise fall back to a plain toggle
        // of the current profile, so a crafted intent cannot pin the user to an arbitrary id.
        // One that is never the selected profile (Tailcat) leaves the service as it is.
        val requestedId = profileId
        if (DnsSettings.local) {
            when {
                requestedId >= 0L -> Toast.makeText(this, R.string.dns_mode_return, Toast.LENGTH_LONG).show()

                state.canStop -> NekoBox.stopService()

                state == BaseService.State.Stopped && xyz.nekobyte.nekobox.bg.NetworkAutomation.unattendedStartBlocked() == null ->
                    NekoBox.startLocalService(DnsSettings.mode)

                else -> Toast.makeText(this, R.string.dns_service_invalid, Toast.LENGTH_LONG).show()
            }
            finish()
            return
        }
        runOnDefaultDispatcher {
            val named = namedProfile(requestedId, requestedId.takeIf { it > 0L }?.let { ProfileDatabase.proxyDao.getById(it) })
            runOnMainDispatcher {
                when (shortcutAction(state, named, requestedId, DataStore.selectedProxy)) {
                    ShortcutAction.STOP -> NekoBox.stopService()

                    ShortcutAction.SWITCH -> {
                        DataStore.selectedProxy = requestedId
                        NekoBox.reloadService(requestedId)
                    }

                    ShortcutAction.START -> {
                        if (named == NamedProfile.SELECT) DataStore.selectedProxy = requestedId
                        NekoBox.startService(if (named == NamedProfile.SELECT) requestedId else -1L)
                    }

                    ShortcutAction.REFUSE -> Toast.makeText(this@QuickToggleShortcut, R.string.tailcat_not_selectable, Toast.LENGTH_LONG).show()

                    ShortcutAction.NONE -> Unit
                }
                finish()
            }
        }
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}

    override fun onDestroy() {
        confirmation?.dismiss()
        connection.disconnect(this)
        super.onDestroy()
    }
}

/** What a shortcut does. */
internal enum class ShortcutAction { STOP, SWITCH, START, REFUSE, NONE }

/**
 * What a shortcut naming [namedId] ([named] as stored) does in [state] with [selected] the selected profile: a running
 * service stops for its own or no profile and switches to another; a stopped one starts. A profile that is never the
 * selected one (Tailcat) is refused, and the service stays as it is.
 */
internal fun shortcutAction(state: BaseService.State, named: NamedProfile, namedId: Long, selected: Long) = when {
    named == NamedProfile.REFUSE -> ShortcutAction.REFUSE
    state.canStop -> if (named == NamedProfile.NONE || namedId == selected) ShortcutAction.STOP else ShortcutAction.SWITCH
    state == BaseService.State.Stopped -> ShortcutAction.START
    else -> ShortcutAction.NONE
}
