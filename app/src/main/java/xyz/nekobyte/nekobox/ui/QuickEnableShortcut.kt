/*
 *                                                                             *
 *  Copyright (C) 2017 by Max Lv <[Email0]>                          *
 *  Copyright (C) 2017 by Mygod Studio <[Email1]>  *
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

package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.content.pm.ShortcutManager
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.core.content.getSystemService
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.dns.DnsSettings

class QuickEnableShortcut :
    Activity(),
    NekoBoxConnection.Callback {
    private val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_SHORTCUT)
    private var confirmation: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        confirmation = confirmVpnShortcut(R.string.quick_enable, R.string.shortcut_enable_confirmation) {
            connection.connect(this, this)
        }
        if (Build.VERSION.SDK_INT >= 25) {
            getSystemService<ShortcutManager>()!!.reportShortcutUsed("enable")
        }
    }

    override fun onServiceConnected(service: INekoBoxService) {
        val state = BaseService.State.values()[service.state]
        if (state == BaseService.State.Stopped) {
            when {
                !DnsSettings.local -> NekoBox.startService()
                NetworkAutomation.unattendedStartBlocked() == null -> NekoBox.startLocalService(DnsSettings.mode)
                else -> android.widget.Toast.makeText(this, R.string.dns_service_invalid, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        finish()
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}

    override fun onDestroy() {
        confirmation?.dismiss()
        connection.disconnect(this)
        super.onDestroy()
    }
}
