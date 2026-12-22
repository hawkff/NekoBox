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

import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.dns.DnsSettings

class QuickEnableShortcut : ConfirmedShortcut("enable", R.string.quick_enable, R.string.shortcut_enable_confirmation) {
    override fun act(state: BaseService.State) {
        if (state == BaseService.State.Stopped) {
            when {
                !DnsSettings.local -> NekoBox.startService()
                NetworkAutomation.unattendedStartBlocked() == null -> NekoBox.startLocalService(DnsSettings.mode)
                else -> android.widget.Toast.makeText(this, R.string.dns_service_invalid, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
}
